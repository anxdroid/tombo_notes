package com.anxdroid.tombonotes.ui.drawing

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.strokes.Stroke
import androidx.input.motionprediction.MotionEventPredictor
import com.anxdroid.tombonotes.core.ink.BrushKind
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.core.ink.InkRenderer
import com.anxdroid.tombonotes.core.ink.InkStroke

enum class DrawTool { Pen, Marker, Highlighter, Eraser, Lasso, Objects }

/**
 * Tela di disegno ottimizzata per S Pen:
 * - rendering a bassa latenza (front buffer) di [InProgressStrokesView] + motion prediction;
 * - pressione/tilt/orientamento registrati negli input del tratto;
 * - tasto laterale S Pen (BUTTON_STYLUS_PRIMARY) o punta gomma (TOOL_TYPE_ERASER) = gomma temporanea;
 * - palm rejection: con stilo attivo i tocchi delle dita sono ignorati; ACTION_CANCEL/FLAG_CANCELED
 *   annullano il tratto; le dita disegnano solo se [fingerDrawing];
 * - hover della S Pen mostra il cursore della gomma;
 * - lazo per selezionare tratti, spostarli, ricolorarli o eliminarli.
 *
 * Coordinate: il documento usa una larghezza logica fissa ([LOGICAL_WIDTH]) indipendente dallo
 * schermo, così un disegno riaperto su un altro dispositivo o in un altro orientamento non si deforma.
 */
@SuppressLint("ViewConstructor")
class DrawingCanvasView(context: Context) : FrameLayout(context) {

    var tool: DrawTool = DrawTool.Pen
        set(value) { field = value; if (value != DrawTool.Lasso) clearSelection() }
    var colorArgb: Int = 0xFF1A1A1A.toInt()
    /** Spessore in unità logiche. */
    var brushSize: Float = 4f
    var fingerDrawing: Boolean = false

    /** Foto di sfondo (scrivi su foto): scalata alla larghezza logica, non fa parte del documento. */
    var photo: android.graphics.Bitmap? = null
        set(value) {
            field = value
            value?.let { docHeight = docWidth * it.height / it.width }
            finishedView.invalidate()
        }
    private val bgPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    var onDocumentChanged: ((InkDocument) -> Unit)? = null
    var onHistoryChanged: ((canUndo: Boolean, canRedo: Boolean) -> Unit)? = null
    var onSelectionChanged: ((hasSelection: Boolean) -> Unit)? = null

    private var docWidth = LOGICAL_WIDTH
    private var docHeight = LOGICAL_WIDTH * 1.4f
    private var strokes: List<InkStroke> = emptyList()
    /** Immagini posizionate sul foglio (strumento Oggetti: sposta, ridimensiona, ruota). */
    private var images: List<com.anxdroid.tombonotes.core.ink.InkImage> = emptyList()
    private var selectedImage = -1

    /** Stato completo per annulla/ripeti: tratti + immagini. */
    private data class Snapshot(val strokes: List<InkStroke>, val images: List<com.anxdroid.tombonotes.core.ink.InkImage>)
    private val undoStack = ArrayDeque<Snapshot>()
    private val redoStack = ArrayDeque<Snapshot>()
    private fun snapshot() = Snapshot(strokes, images)
    private fun restore(sn: Snapshot) { strokes = sn.strokes; images = sn.images; selectedImage = -1; onImageSelected?.invoke(false) }

    var onImageSelected: ((Boolean) -> Unit)? = null

    private val scale get() = if (width == 0) 1f else width / docWidth        // logico → view
    private val toWorld get() = Matrix().apply { setScale(1f / scale, 1f / scale) }

    private val finishedView = FinishedStrokesView(context)
    private val inProgress = InProgressStrokesView(context)
    private val predictor: MotionEventPredictor = MotionEventPredictor.newInstance(this)

    /** Tratti in corso: pointerId → (id Ink, tipo pennello). */
    private val active = HashMap<Int, Pair<InProgressStrokeId, BrushKind>>()
    private val pendingKinds = HashMap<InProgressStrokeId, BrushKind>()
    private var stylusActive = false

    // Gomma / lazo / hover
    private var erasing = false
    private var eraseSnapshot: List<InkStroke>? = null
    private val lassoPath = Path()
    private var lassoActive = false
    private var selection: Set<Int> = emptySet()   // indici in [strokes]
    private var dragging = false
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragDx = 0f
    private var dragDy = 0f
    private var hoverX = -1f
    private var hoverY = -1f

    init {
        addView(finishedView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(inProgress, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        inProgress.eagerInit()
        inProgress.addFinishedStrokesListener(object : InProgressStrokesFinishedListener {
            override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
                val kinds = pendingKinds
                pushUndo()
                this@DrawingCanvasView.strokes = this@DrawingCanvasView.strokes + strokes.map { (id, s) ->
                    InkStroke(s, kinds.remove(id) ?: BrushKind.Pen)
                }
                inProgress.removeFinishedStrokes(strokes.keys)
                changed()
            }
        })
        setWillNotDraw(false)
    }

    fun setDocument(doc: InkDocument) {
        docWidth = doc.width.takeIf { it > 0 } ?: LOGICAL_WIDTH
        docHeight = doc.height.takeIf { it > 0 } ?: (docWidth * 1.4f)
        strokes = doc.strokes
        images = doc.images
        selectedImage = -1
        undoStack.clear(); redoStack.clear()
        clearSelection()
        finishedView.invalidate()
        notifyHistory()
    }

    fun document(): InkDocument = InkDocument(docWidth, maxOf(docHeight, visibleLogicalHeight()), strokes, images)

    fun undo() {
        val prev = undoStack.removeLastOrNull() ?: return
        redoStack.addLast(snapshot())
        restore(prev)
        clearSelection()
        changed()
    }

    fun redo() {
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.addLast(snapshot())
        restore(next)
        clearSelection()
        changed()
    }

    fun clearAll() {
        if (strokes.isEmpty() && images.isEmpty()) return
        pushUndo()
        strokes = emptyList()
        images = emptyList(); selectedImage = -1; onImageSelected?.invoke(false)
        clearSelection()
        changed()
    }

    fun deleteSelection() {
        if (selection.isEmpty()) return
        pushUndo()
        strokes = strokes.filterIndexed { i, _ -> i !in selection }
        clearSelection()
        changed()
    }

    fun recolorSelection(argb: Int) {
        if (selection.isEmpty()) return
        pushUndo()
        strokes = strokes.mapIndexed { i, s -> if (i in selection) s.recolored(argb) else s }
        changed()
    }

    // ---------------------------------------------------------------------------------------
    // Input
    // ---------------------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(raw: MotionEvent): Boolean {
        if (com.anxdroid.tombonotes.BuildConfig.DEBUG) logPen(raw)
        // Samsung S Pen: con il tasto laterale premuto il sistema invia azioni proprietarie
        // (211 = down, 213 = move, 212 = up) invece di DOWN/MOVE/UP. Le normalizziamo e le
        // trattiamo come gomma, come in Samsung Notes.
        val samsungButton = raw.actionMasked in SAMSUNG_PEN_ACTIONS
        val event = if (samsungButton) MotionEvent.obtain(raw).apply {
            action = when (raw.actionMasked) {
                SAMSUNG_PEN_DOWN -> MotionEvent.ACTION_DOWN
                SAMSUNG_PEN_UP -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
        } else raw
        try {
            return handleTouch(event, forceEraser = samsungButton)
        } finally {
            if (event !== raw) event.recycle()
        }
    }

    private var lastPenLog = 0L

    /** Solo debug: eventi grezzi della penna (tipo strumento, pressione, inclinazione, pulsanti). */
    private fun logPen(e: MotionEvent) {
        val now = System.currentTimeMillis()
        val important = e.actionMasked != MotionEvent.ACTION_MOVE && e.actionMasked != SAMSUNG_PEN_MOVE
        if (!important && now - lastPenLog < 80) return
        lastPenLog = now
        android.util.Log.d(
            "TomboPen",
            "action=${e.actionMasked} tool=${e.getToolType(0)} buttons=${e.buttonState} " +
                "pressure=${"%.3f".format(e.pressure)} tilt=${"%.2f".format(e.getAxisValue(MotionEvent.AXIS_TILT))} " +
                "size=${"%.3f".format(e.size)} x=${e.x.toInt()} y=${e.y.toInt()} history=${e.historySize}",
        )
    }

    private fun handleTouch(event: MotionEvent, forceEraser: Boolean): Boolean {
        val index = event.actionIndex
        val pointerId = event.getPointerId(index)
        val toolType = event.getToolType(index)
        val isStylus = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER
        val isFinger = toolType == MotionEvent.TOOL_TYPE_FINGER

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            stylusActive = isStylus
            // Latenza minima per lo stilo (API 30+); su Android 10 il front-buffer di Ink basta.
            if (android.os.Build.VERSION.SDK_INT >= 30) requestUnbufferedDispatch(event)
        }
        // Palm rejection: mentre la penna è giù, le dita non contano; senza fingerDrawing le dita non disegnano.
        if (isFinger && (stylusActive || (!fingerDrawing && tool != DrawTool.Lasso && tool != DrawTool.Objects))) return true

        val sideButton = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        val effective = when {
            forceEraser || toolType == MotionEvent.TOOL_TYPE_ERASER || (isStylus && sideButton) -> DrawTool.Eraser
            else -> tool
        }

        if (effective == DrawTool.Eraser) {
            cancelActiveStrokes(event)
            return handleEraser(event)
        }
        if (effective == DrawTool.Lasso) return handleLasso(event)
        if (effective == DrawTool.Objects) return handleObjects(event)
        return handleDraw(event, pointerId, effective)
    }

    private fun handleDraw(event: MotionEvent, pointerId: Int, effective: DrawTool): Boolean {
        predictor.record(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (active.isNotEmpty()) return true // un tratto alla volta (evita tratti fantasma del palmo)
                val kind = when (effective) {
                    DrawTool.Marker -> BrushKind.Marker
                    DrawTool.Highlighter -> BrushKind.Highlighter
                    else -> BrushKind.Pen
                }
                val color = if (kind == BrushKind.Highlighter) (colorArgb and 0x00FFFFFF) or (0x66 shl 24) else colorArgb
                val size = when (kind) { BrushKind.Highlighter -> brushSize * 4f; BrushKind.Marker -> brushSize * 1.5f; else -> brushSize }
                val brush = Brush.createWithColorIntArgb(kind.family(), color, size, 0.05f)
                val id = inProgress.startStroke(event, pointerId, brush, toWorld, Matrix())
                active[pointerId] = id to kind
                pendingKinds[id] = kind
            }
            MotionEvent.ACTION_MOVE -> {
                val prediction = predictor.predict()
                try {
                    for (i in 0 until event.pointerCount) {
                        val pid = event.getPointerId(i)
                        val (id, _) = active[pid] ?: continue
                        inProgress.addToStroke(event, pid, id, prediction)
                    }
                } finally {
                    prediction?.recycle()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pid = event.getPointerId(event.actionIndex)
                val (id, _) = active.remove(pid) ?: return true
                if ((event.flags and MotionEvent.FLAG_CANCELED) != 0) {
                    inProgress.cancelStroke(id, event)
                    pendingKinds.remove(id)
                } else {
                    inProgress.finishStroke(event, pid, id)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) stylusActive = false
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelActiveStrokes(event)
                stylusActive = false
            }
        }
        return true
    }

    private fun cancelActiveStrokes(event: MotionEvent) {
        active.values.forEach { (id, _) -> inProgress.cancelStroke(id, event); pendingKinds.remove(id) }
        active.clear()
    }

    private fun handleEraser(event: MotionEvent): Boolean {
        val x = event.x / scale
        val y = event.y / scale
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                erasing = true
                eraseSnapshot = strokes
                eraseAt(x, y)
            }
            MotionEvent.ACTION_MOVE -> if (erasing) {
                for (h in 0 until event.historySize) eraseAt(event.getHistoricalX(h) / scale, event.getHistoricalY(h) / scale)
                eraseAt(x, y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                erasing = false
                val snapshot = eraseSnapshot
                eraseSnapshot = null
                if (snapshot != null && snapshot !== strokes && snapshot.size != strokes.size) {
                    undoStack.addLast(Snapshot(snapshot, images)); redoStack.clear()
                    changed()
                }
                stylusActive = false
            }
        }
        val ended = event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL
        hoverX = if (ended) -1f else event.x
        hoverY = event.y
        invalidate()
        return true
    }

    private fun eraseAt(x: Float, y: Float) {
        val radius = ERASER_RADIUS
        val remaining = strokes.filterNot { it.hitTest(x, y, radius) }
        if (remaining.size != strokes.size) {
            strokes = remaining
            finishedView.invalidate()
        }
    }

    private fun handleLasso(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val bounds = selectionBoundsView()
                if (bounds != null && bounds.contains(x, y)) {
                    dragging = true; dragStartX = x; dragStartY = y; dragDx = 0f; dragDy = 0f
                } else {
                    clearSelection()
                    lassoPath.reset(); lassoPath.moveTo(x, y); lassoActive = true
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging) {
                    dragDx = x - dragStartX; dragDy = y - dragStartY
                    finishedView.invalidate()
                } else if (lassoActive) {
                    lassoPath.lineTo(x, y)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    if (dragDx != 0f || dragDy != 0f) {
                        pushUndo()
                        val ddx = dragDx / scale
                        val ddy = dragDy / scale
                        strokes = strokes.mapIndexed { i, s -> if (i in selection) s.moved(ddx, ddy) else s }
                        dragDx = 0f; dragDy = 0f
                        changed()
                    }
                } else if (lassoActive) {
                    lassoActive = false
                    lassoPath.close()
                    selectInLasso()
                }
            }
        }
        invalidate()
        return true
    }

    private fun selectInLasso() {
        val bounds = RectF().also { lassoPath.computeBounds(it, true) }
        val region = Region().apply {
            setPath(lassoPath, Region(bounds.left.toInt(), bounds.top.toInt(), bounds.right.toInt() + 1, bounds.bottom.toInt() + 1))
        }
        selection = strokes.indices.filter { i ->
            val b = strokes[i].bounds() ?: return@filter false
            val cx = (b.xMin + b.xMax) / 2 * scale
            val cy = (b.yMin + b.yMax) / 2 * scale
            region.contains(cx.toInt(), cy.toInt())
        }.toSet()
        lassoPath.reset()
        onSelectionChanged?.invoke(selection.isNotEmpty())
        finishedView.invalidate()
    }

    private fun clearSelection() {
        if (selection.isEmpty() && !lassoActive) return
        selection = emptySet()
        lassoActive = false
        lassoPath.reset()
        onSelectionChanged?.invoke(false)
        finishedView.invalidate()
        invalidate()
    }

    private fun selectionBoundsView(): RectF? {
        if (selection.isEmpty()) return null
        val boxes = selection.mapNotNull { strokes.getOrNull(it)?.bounds() }
        if (boxes.isEmpty()) return null
        val r = RectF(boxes.minOf { it.xMin }, boxes.minOf { it.yMin }, boxes.maxOf { it.xMax }, boxes.maxOf { it.yMax })
        return RectF(r.left * scale - PAD, r.top * scale - PAD, r.right * scale + PAD, r.bottom * scale + PAD)
    }

    /** Clic del tasto con la penna sollevata (solo se Air command è disattivato): alterna penna/gomma. */
    var onPenButtonHoverClick: (() -> Unit)? = null

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            if (com.anxdroid.tombonotes.BuildConfig.DEBUG) android.util.Log.d("TomboPen", "canvas hover button press")
            onPenButtonHoverClick?.invoke()
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        val tt = event.getToolType(0)
        if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) {
            hoverX = if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) -1f else event.x
            hoverY = event.y
            invalidate()
            return true
        }
        return super.onHoverEvent(event)
    }

    // ---------------------------------------------------------------------------------------
    // Disegno overlay (selezione, lazo, cursore gomma)
    // ---------------------------------------------------------------------------------------

    private val overlayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3f; color = 0xFF3D7BF7.toInt()
        pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
    }
    private val eraserPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = 0x99000000.toInt() }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (lassoActive) canvas.drawPath(lassoPath, overlayPaint)
        selectionBoundsView()?.let { r -> r.offset(dragDx, dragDy); canvas.drawRect(r, overlayPaint) }
        if (hoverX >= 0 && (tool == DrawTool.Eraser || erasing)) canvas.drawCircle(hoverX, hoverY, ERASER_RADIUS * scale, eraserPaint)
        if (tool == DrawTool.Objects) images.getOrNull(selectedImage)?.let { drawImageHandles(canvas, it) }
    }

    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D7BF7.toInt() }
    private val handleLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D7BF7.toInt(); style = Paint.Style.STROKE }

    /** Riquadro ruotato + maniglia di ridimensionamento (angolo) e di rotazione (sopra). */
    private fun drawImageHandles(canvas: Canvas, img: com.anxdroid.tombonotes.core.ink.InkImage) {
        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(img.cx, img.cy)
        canvas.rotate(img.rotationDeg)
        handleLine.strokeWidth = 3f / scale
        canvas.drawRect(-img.w / 2, -img.h / 2, img.w / 2, img.h / 2, handleLine)
        canvas.drawLine(0f, -img.h / 2, 0f, -img.h / 2 - ROTATE_OFFSET, handleLine)
        canvas.drawCircle(0f, -img.h / 2 - ROTATE_OFFSET, HANDLE_RADIUS, handleFill)
        canvas.drawCircle(img.w / 2, img.h / 2, HANDLE_RADIUS, handleFill)
        canvas.restore()
    }

    // ---------------------------------------------------------------------------------------
    // Immagini sul foglio
    // ---------------------------------------------------------------------------------------

    /** Inserisce un'immagine (JPEG) al centro della parte visibile, larga il 60% del foglio, e la seleziona. */
    fun addImage(jpeg: ByteArray) {
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts)
        if (opts.outWidth <= 0) return
        val w = docWidth * 0.6f
        val h = w * opts.outHeight / opts.outWidth
        pushUndo()
        images = images + com.anxdroid.tombonotes.core.ink.InkImage(
            java.util.UUID.randomUUID().toString(), jpeg, docWidth / 2, maxOf(h / 2 + 20f, visibleLogicalHeight() / 2), w, h, 0f)
        selectedImage = images.lastIndex
        onImageSelected?.invoke(true)
        changed()
    }

    /** Chiamata quando si tocca (senza trascinare) un'icona audio/posizione con lo strumento Oggetti. */
    var onMarkerActivated: ((com.anxdroid.tombonotes.core.ink.InkImage) -> Unit)? = null

    /** Inserisce un'icona (audio o posizione) nella parte visibile del foglio e la seleziona. */
    fun addMarker(marker: (cx: Float, cy: Float) -> com.anxdroid.tombonotes.core.ink.InkImage) {
        pushUndo()
        val step = (images.count { it.isMarker } % 6) * 30f   // le icone successive non si sovrappongono del tutto
        images = images + marker(docWidth / 2 + step, visibleLogicalHeight() / 2 + step)
        selectedImage = images.lastIndex
        onImageSelected?.invoke(true)
        changed()
    }

    fun deleteSelectedImage() {
        if (selectedImage !in images.indices) return
        pushUndo()
        images = images.filterIndexed { i, _ -> i != selectedImage }
        selectedImage = -1
        onImageSelected?.invoke(false)
        changed()
    }

    private enum class ObjDrag { None, Move, Resize, Rotate, Pinch }
    private var objDrag = ObjDrag.None
    private var objStart: com.anxdroid.tombonotes.core.ink.InkImage? = null
    private var objSnapshot: Snapshot? = null
    private var objX = 0f
    private var objY = 0f
    private var pinchDist = 0f
    private var pinchAngle = 0f
    private var objMoved = false

    private fun handleObjects(event: MotionEvent): Boolean {
        val x = event.x / scale
        val y = event.y / scale
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                objSnapshot = snapshot()
                objX = x; objY = y; objMoved = false
                val sel = images.getOrNull(selectedImage)
                objDrag = when {
                    sel != null && near(sel, 0f, -sel.h / 2 - ROTATE_OFFSET, x, y) -> ObjDrag.Rotate
                    sel != null && near(sel, sel.w / 2, sel.h / 2, x, y) -> ObjDrag.Resize
                    else -> {
                        selectedImage = images.indexOfLast { it.contains(x, y) }
                        onImageSelected?.invoke(selectedImage >= 0)
                        if (selectedImage >= 0) ObjDrag.Move else ObjDrag.None
                    }
                }
                objStart = images.getOrNull(selectedImage)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount == 2 && selectedImage >= 0) {
                objDrag = ObjDrag.Pinch
                objStart = images[selectedImage]
                pinchDist = pointerDist(event); pinchAngle = pointerAngle(event)
            }
            MotionEvent.ACTION_MOVE -> {
                val start = objStart ?: return true
                if (kotlin.math.hypot(x - objX, y - objY) > TAP_SLOP) objMoved = true
                val updated = when (objDrag) {
                    ObjDrag.Move -> start.copy(cx = start.cx + (x - objX), cy = start.cy + (y - objY))
                    ObjDrag.Resize -> {
                        val (lx, ly) = start.toLocal(x, y)
                        val f = (kotlin.math.hypot(lx, ly) / start.radius).coerceAtLeast(MIN_IMAGE / start.w)
                        start.copy(w = start.w * f, h = start.h * f)
                    }
                    ObjDrag.Rotate -> {
                        val deg = Math.toDegrees(kotlin.math.atan2((y - start.cy).toDouble(), (x - start.cx).toDouble())).toFloat() + 90f
                        start.copy(rotationDeg = snapAngle(deg))
                    }
                    ObjDrag.Pinch -> if (event.pointerCount >= 2 && pinchDist > 0f) {
                        val f = (pointerDist(event) / pinchDist).coerceAtLeast(MIN_IMAGE / start.w)
                        start.copy(w = start.w * f, h = start.h * f, rotationDeg = start.rotationDeg + (pointerAngle(event) - pinchAngle))
                    } else start
                    ObjDrag.None -> return true
                }
                images = images.toMutableList().also { it[selectedImage] = updated }
                finishedView.invalidate(); invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> if (objDrag == ObjDrag.Pinch) {
                objDrag = ObjDrag.None
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val before = objSnapshot
                val tapped = images.getOrNull(selectedImage)
                if (event.actionMasked == MotionEvent.ACTION_UP && !objMoved && objDrag == ObjDrag.Move && tapped != null && tapped.isMarker) {
                    onMarkerActivated?.invoke(tapped)
                }
                if (before != null && before.images != images) {
                    undoStack.addLast(before); redoStack.clear()
                    changed()
                }
                objDrag = ObjDrag.None; objStart = null; objSnapshot = null
                invalidate()
            }
        }
        return true
    }

    /** Il punto (x,y) è vicino alla maniglia in coordinate locali (hx,hy) dell'immagine? */
    private fun near(img: com.anxdroid.tombonotes.core.ink.InkImage, hx: Float, hy: Float, x: Float, y: Float): Boolean {
        val (lx, ly) = img.toLocal(x, y)
        return kotlin.math.hypot(lx - hx, ly - hy) <= HANDLE_RADIUS * 2.2f
    }

    /** Aggancio a multipli di 15° entro ±4°: ruotare "dritto" con la penna è facile. */
    private fun snapAngle(deg: Float): Float {
        val nearest = Math.round(deg / 15f) * 15f
        return if (kotlin.math.abs(deg - nearest) < 4f) nearest else deg
    }

    private fun pointerDist(e: MotionEvent) = kotlin.math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1)) / scale
    private fun pointerAngle(e: MotionEvent) =
        Math.toDegrees(kotlin.math.atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble())).toFloat()

    private fun visibleLogicalHeight() = if (height == 0) 0f else height / scale

    private fun pushUndo() {
        undoStack.addLast(snapshot())
        if (undoStack.size > MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()
    }

    private fun changed() {
        finishedView.invalidate()
        invalidate()
        notifyHistory()
        onDocumentChanged?.invoke(document())
    }

    private fun notifyHistory() = onHistoryChanged?.invoke(undoStack.isNotEmpty(), redoStack.isNotEmpty())

    /** Vista dei tratti completati (sotto il layer a bassa latenza). */
    private inner class FinishedStrokesView(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.scale(scale, scale)
            photo?.let { bg -> canvas.drawBitmap(bg, null, RectF(0f, 0f, docWidth, docWidth * bg.height / bg.width), bgPaint) }
            images.forEach { InkRenderer.draw(canvas, it) }
            val ddx = dragDx / scale
            val ddy = dragDy / scale
            strokes.forEachIndexed { i, s ->
                if (dragging && i in selection) InkRenderer.draw(canvas, s.moved(ddx, ddy)) else InkRenderer.draw(canvas, s)
            }
            canvas.restore()
        }
    }

    companion object {
        const val LOGICAL_WIDTH = 1000f
        // Azioni proprietarie Samsung (S Pen con tasto laterale premuto).
        private const val SAMSUNG_PEN_DOWN = 211
        private const val SAMSUNG_PEN_UP = 212
        private const val SAMSUNG_PEN_MOVE = 213
        private val SAMSUNG_PEN_ACTIONS = setOf(SAMSUNG_PEN_DOWN, SAMSUNG_PEN_UP, SAMSUNG_PEN_MOVE)
        const val ERASER_RADIUS = 10f
        private const val PAD = 12f
        private const val MAX_UNDO = 100
        private const val HANDLE_RADIUS = 14f
        private const val ROTATE_OFFSET = 60f
        private const val MIN_IMAGE = 60f
        private const val TAP_SLOP = 12f
    }
}
