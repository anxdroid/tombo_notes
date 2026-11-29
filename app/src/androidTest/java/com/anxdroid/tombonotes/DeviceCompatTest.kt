package com.anxdroid.tombonotes

import android.os.Build
import android.util.Log
import androidx.ink.brush.InputToolType
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.anxdroid.tombonotes.core.crypto.Argon2KtHasher
import com.anxdroid.tombonotes.core.crypto.BitwardenCryptoManager
import com.anxdroid.tombonotes.core.crypto.KdfConfig
import com.anxdroid.tombonotes.core.ink.BrushKind
import com.anxdroid.tombonotes.core.ink.InkDocument
import com.anxdroid.tombonotes.core.ink.InkStroke
import kotlinx.coroutines.test.runTest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.KeyPairGenerator
import kotlin.random.Random
import kotlin.system.measureTimeMillis

/**
 * Verifiche da eseguire sul dispositivo reale (librerie native e provider crypto di Android):
 * argon2kt vs BouncyCastle, PBKDF2/RSA su Conscrypt, formato .tink con Ink nativo.
 */
@RunWith(AndroidJUnit4::class)
class DeviceCompatTest {

    private val argon = Argon2KtHasher()
    private val crypto = BitwardenCryptoManager(argon)

    @Test
    fun packageName() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(ctx.packageName.startsWith("com.anxdroid.tombonotes"))
        Log.i(TAG, "Device: ${Build.MANUFACTURER} ${Build.MODEL} API ${Build.VERSION.SDK_INT}")
    }

    /** argon2kt (nativo) deve coincidere con un'implementazione indipendente (BouncyCastle). */
    @Test
    fun argon2kt_matchesBouncyCastle() {
        repeat(3) {
            val pw = Random.nextBytes(12)
            val salt = Random.nextBytes(32)
            val native = argon.hash(pw, salt, iterations = 2, memoryKiB = 16 * 1024, parallelism = 2, outputLength = 32)
            assertArrayEquals(native, bouncyArgon(pw, salt, 2, 16 * 1024, 2, 32))
        }
    }

    /** Tempo del KDF con i parametri predefiniti di Bitwarden (Argon2id 3/64 MiB/4): deve restare accettabile. */
    @Test
    fun argon2_defaultParams_timing() = runTest {
        val ms = measureTimeMillis {
            crypto.deriveMasterKey("password-di-prova".toCharArray(), "user@example.com", KdfConfig.Argon2id(3, 64, 4))
        }
        Log.i(TAG, "Argon2id 3/64MiB/4: ${ms}ms")
        assertTrue("Argon2 troppo lento: ${ms}ms", ms < 15_000)
    }

    /** PBKDF2 di piattaforma (Conscrypt) deve codificare la password in UTF-8 come Bitwarden. */
    @Test
    fun pbkdf2_platformUsesUtf8() = runTest {
        val password = "pàsswørd€-日本"
        val email = "Utente@Example.com"
        lateinit var platform: ByteArray
        val ms = measureTimeMillis {
            platform = crypto.deriveMasterKey(password.toCharArray(), email, KdfConfig.Pbkdf2Sha256(600_000))
        }
        Log.i(TAG, "PBKDF2 600k: ${ms}ms")
        val manual = crypto.pbkdf2Sha256(password.toByteArray(Charsets.UTF_8), email.lowercase().toByteArray(), 600_000, 32)
        assertArrayEquals(manual, platform)
    }

    /** RSA-OAEP SHA-1 (type 4) e SHA-256/MGF1-SHA256 (type 3) sul provider Android. */
    @Test
    fun rsaOaep_onConscrypt() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        for (sha256 in listOf(false, true)) {
            val key = crypto.generateSymmetricKey()
            val enc = crypto.rsaEncrypt(key.toBytes(), kp.public.encoded, sha256)
            assertArrayEquals(key.toBytes(), crypto.decryptOrganizationKey(enc, kp.private.encoded).toBytes())
        }
        assertArrayEquals(kp.public.encoded, crypto.derivePublicKey(kp.private.encoded))
    }

    /** Formato .tink: i tratti restano oggetti vivi (input, colore, traslazione) dopo encode/decode. */
    @Test
    fun tink_roundTrip_keepsStrokesEditable() {
        val strokes = (0 until 3).map { i ->
            val batch = MutableStrokeInputBatch()
            for (t in 0 until 20) batch.add(InputToolType.STYLUS, 100f + t * 10, 200f + i * 50, t * 8L)
            val brush = androidx.ink.brush.Brush.createWithColorIntArgb(BrushKind.Pen.family(), 0xFF000000.toInt(), 4f, 0.05f)
            InkStroke(Stroke(brush, batch), BrushKind.Pen)
        }
        val edited = strokes.mapIndexed { i, s -> if (i == 1) s.moved(30f, 40f).recolored(0xFFE53935.toInt()) else s }
        val doc = InkDocument(1000f, 1400f, edited)
        val bytes = doc.encode()
        Log.i(TAG, ".tink 3 tratti × 20 punti: ${bytes.size} byte")
        val back = InkDocument.decode(bytes)

        assertEquals(3, back.strokes.size)
        assertEquals(20, back.strokes[0].stroke.inputs.size)
        assertEquals(30f, back.strokes[1].dx, 0.001f)
        assertEquals(40f, back.strokes[1].dy, 0.001f)
        assertEquals(0xFFE53935.toInt(), back.strokes[1].stroke.brush.colorIntArgb)
        // Hit-test su un tratto spostato: vale la nuova posizione, non quella originale.
        assertTrue(back.strokes[1].hitTest(100f + 30f + 50f, 250f + 40f, 6f))
        assertFalse(back.strokes[1].hitTest(100f + 50f, 250f, 3f))
    }

    /** .tink v2: immagine sul foglio con posizione, dimensioni e rotazione; hit-test sull'immagine ruotata. */
    @Test
    fun tink_v2_imagesRoundTrip() {
        val bmp = android.graphics.Bitmap.createBitmap(40, 20, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF1E88E5.toInt()) }
        val jpeg = java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val img = com.anxdroid.tombonotes.core.ink.InkImage("img1", jpeg, cx = 500f, cy = 400f, w = 400f, h = 200f, rotationDeg = 90f)
        val back = InkDocument.decode(InkDocument(1000f, 1400f, emptyList(), listOf(img)).encode())
        assertEquals(1, back.images.size)
        val r = back.images[0]
        assertEquals(90f, r.rotationDeg, 0.001f)
        assertEquals(400f, r.w, 0.001f)
        assertTrue(r.bitmap != null)
        // Ruotata di 90°: è "alta" 400 e "larga" 200.
        assertTrue(r.contains(500f, 400f + 180f))
        assertFalse(r.contains(500f + 180f, 400f))
        assertFalse(back.isEmpty)
    }

    /** .tink v3: icone audio (con la clip incorporata) e posizione; senza icone il file resta v2 per i client vecchi. */
    @Test
    fun tink_v3_markersRoundTrip() {
        val clip = ByteArray(300) { it.toByte() }
        val doc = InkDocument(1000f, 1400f, emptyList(), listOf(
            com.anxdroid.tombonotes.core.ink.InkImage.audio("a1", clip, 200f, 300f),
            com.anxdroid.tombonotes.core.ink.InkImage.place("p1", 45.4642, 9.19, "Duomo", 600f, 300f),
        ))
        val bytes = doc.encode()
        assertEquals(3, bytes[4].toInt())
        val back = InkDocument.decode(bytes)
        assertEquals(2, back.images.size)
        assertTrue(back.images[0].jpeg.contentEquals(clip))
        assertEquals(com.anxdroid.tombonotes.core.ink.InkImage.KIND_PLACE, back.images[1].kind)
        assertEquals(45.4642, back.images[1].lat, 1e-9)
        assertEquals("Duomo", back.images[1].label)
        assertTrue(back.images[1].bitmap != null)
        assertEquals("p1", back.markerAt(610f, 310f)?.id)
        assertEquals(null, back.markerAt(900f, 900f))
        assertEquals(2, InkDocument(1000f, 1400f, emptyList()).encode()[4].toInt())
    }

    /**
     * Un .tink scritto dall'app iOS (TinkDocument.encode in Swift: protobuf + gzip scritti a mano) deve essere
     * accettato dal vero decoder di Ink e dare tratti con punti, pressione e traslazione corretti.
     */
    @Test
    fun tink_writtenByIos_decodesWithInk() {
        val bytes = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context.assets.open("ios-written.tink").readBytes()
        val doc = InkDocument.decode(bytes)
        assertEquals(2, doc.strokes.size)
        assertEquals(40, doc.strokes[0].stroke.inputs.size)
        val first = doc.strokes[0].stroke.inputs.get(0)
        val last = doc.strokes[0].stroke.inputs.get(39)
        assertEquals(100f, first.x, 0.05f); assertEquals(384.7f, last.x, 0.05f)
        assertEquals(1f, last.pressure, 0.01f)
        assertEquals(5f, doc.strokes[1].dx, 0.001f)
        assertEquals(com.anxdroid.tombonotes.core.ink.InkImage.KIND_PLACE, doc.images.single().kind)
        // e si riscrive: round-trip tramite l'encoder Android
        assertEquals(2, InkDocument.decode(doc.encode()).strokes.size)
    }

    private fun bouncyArgon(pw: ByteArray, salt: ByteArray, t: Int, mKiB: Int, p: Int, len: Int): ByteArray {
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withSalt(salt).withIterations(t).withMemoryAsKB(mKiB).withParallelism(p).build()
        return ByteArray(len).also { Argon2BytesGenerator().apply { init(params) }.generateBytes(pw, it) }
    }

    private companion object { const val TAG = "TomboDeviceTest" }
}
