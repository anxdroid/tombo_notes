# Formato note Tombo — specifica per client terzi (es. web vault di Vaultwarden)

Versione: 2026-11-28. Fonte di verità: codice dell'app Android (`domain/Models.kt`, `ui/editor/NoteBlocks.kt`,
`core/ink/InkDocument.kt`, `data/repository/*`).

## 0. Vincolo fondamentale: end-to-end
Vaultwarden conserva solo dati **cifrati lato client** (EncString Bitwarden). Il server non può leggere né
renderizzare il contenuto. Qualsiasi visualizzazione "formato Tombo" deve avvenire **nel browser, dopo la
decifratura** fatta dal web vault (o da un client equivalente). Non servono modifiche al server Vaultwarden.

## 1. La nota
- Cipher Bitwarden `type = 2` (Secure Note).
- `name` = titolo, `notes` = corpo in Markdown (sottoinsieme sotto). Limite di Vaultwarden: 10.000 caratteri cifrati.
- Chiave: se `cipher.key` è presente (item key) si decifra con la user/org key e poi si usa per name, notes,
  fields e attachments (comportamento standard dei client Bitwarden recenti).
- Custom field booleano `tombo.locked = "true"` → nota "bloccata": in Tombo richiede biometria. Un client web
  dovrebbe almeno nascondere il contenuto finché l'utente non conferma.
- Da Vaultwarden 1.35 le richieste di scrittura dei cipher richiedono `encryptedFor` (user id).

## 2. Markdown del corpo (una riga = un blocco)
| Riga | Significato |
|---|---|
| `# `, `## `, `### ` | Titoli H1–H3 |
| `- ` oppure `* ` | Elenco puntato |
| `- [ ] testo` / `- [x] testo` | Checklist (non spuntato / spuntato) |
| `**grassetto**`, `*corsivo*`, `~~barrato~~` | Formattazione inline |
| `[[ink:<id>]]` | Disegno: allegato `<id>.tink` |
| `[[img:<id>]]` | Immagine: allegato `img-<id>.jpg` (JPEG ≤ 2048 px) + annotazione opzionale `annot-<id>.tink` |
| `[[audio:<id>]]` | Nota audio: allegato `audio-<id>.m4a` (AAC mono) |
| `[[geo:<lat>,<lon>]]` / `[[geo:<lat>,<lon>\|<etichetta>]]` | Posizione: mappa con puntatore (nessun allegato); l'etichetta non contiene `[`, `]`, `\|` né a capo |
| qualsiasi altra riga | Paragrafo |

`<id>` = `[A-Za-z0-9-]+` (UUID). I marcatori occupano sempre una riga intera.

## 3. Allegati
Allegati Bitwarden standard: nome file cifrato con la chiave del cipher, contenuto cifrato con una chiave
per-allegato (`attachment.key`, avvolta con la chiave del cipher), formato EncArrayBuffer
`[0x02][IV 16][MAC 32][ciphertext AES-256-CBC]`, HMAC-SHA256 su IV||ciphertext.

Nomi riservati (da **non mostrare** come allegati normali):
- `<uuid>.tink` — disegni (vedi §4)
- `annot-<imgId>.tink` — scrittura a penna sopra la foto `img-<imgId>.jpg`, stessa scala (vedi §4.3)
- `img-<uuid>.jpg` — immagini inline
- `audio-<uuid>.m4a` — note audio
- `__tombo_history.json` — time machine (vedi §5)

Note tecniche da **nascondere** dall'elenco: cipher con `name` = `__tombo_presence` (presenza in modifica
contemporanea; `notes` = JSON `{deviceId,userId,name,device,noteId,block,excerpt,ts}`; scadono dopo 45 s).

## 4. Formato `.tink` (disegni vettoriali)
Big-endian (Java DataOutputStream).
```
"TINK" | u8 version (1|2|3) | f32 width (=1000 unità logiche) | f32 height | i32 strokeCount
per tratto:
  u8 brushKind  (0 penna a pressione, 1 pennarello, 2 evidenziatore, 255 custom)
  [se 255: i32 len | BrushFamily serializzata ink-storage]
  i32 colorArgb | f32 size | f32 epsilon | f32 dx | f32 dy
  i32 len | StrokeInputBatch serializzata con androidx.ink.storage (protobuf, compresso)
v2, dopo i tratti:
  i32 imageCount
  per immagine: UTF id | i32 len | JPEG | f32 cx | f32 cy | f32 w | f32 h | f32 rotationDeg
v3 (scritta solo se il foglio contiene icone; altrimenti resta v2), per ogni elemento in più:
  u8 kind (0 immagine, 1 audio, 2 posizione) | f64 lat | f64 lon | UTF label
  kind 1: il campo "JPEG" contiene la clip AAC/m4a incorporata (il file resta autosufficiente);
  kind 2: blocco vuoto, coordinate in lat/lon. Le icone (w = h = 96 unità) si disegnano come cerchio blu con
  "play" (audio) o rosso con puntatore (posizione); un tocco riproduce la clip o apre la mappa.
```
- Coordinate in unità logiche: larghezza foglio = 1000, indipendente dallo schermo.
- Il tratto va disegnato traslato di (dx, dy). Le immagini vanno disegnate **sotto** i tratti, centrate in
  (cx, cy), dimensione w×h, ruotate di `rotationDeg` attorno al centro.
- Evidenziatore: colore con alpha 0x66, spessore ×4. Pennarello: spessore ×1,5. Penna Tombo: spessore =
  size × (0,3 + 1,4 × pressione) (pressione normalizzata 0..1, solo stilo).
- Payload `StrokeInputBatch` (androidx.ink.storage), **verificato su disegni reali** (2026-11-28):
  **gzip** → protobuf con questi campi:
  | campo | contenuto | scale tipico |
  |---|---|---|
  | 1 | x (unità logiche) | variabile + `offset` = primo valore |
  | 2 | y | variabile + `offset` |
  | 3 | tempo trascorso (secondi) | 1e-6 (µs) |
  | 4 | pressione 0..1 | 1/4096 |
  | 5 | inclinazione (rad) | ≈ π/8192 |
  | 6 | orientamento (rad) | ≈ 2π/4096 |
  | 7 | tipo di strumento (varint; 3 = stilo) | |
  | 8 | lunghezza unitaria del tratto (cm, f32) | |
  | 9 | f32 (seme del rumore) | |

  I campi 1–6 sono messaggi "run numerico": `1` = delta `sint32` impacchettati (zigzag), `2` = scale (f32),
  `3` = offset (f32, opzionale = 0). Valore_i = offset + scale × Σ_{k≤i} delta_k.

### 4.3 Annotazione di una foto
`annot-<imgId>.tink`: stesso formato; il foglio ha larghezza 1000 = larghezza della foto, l'altezza segue
l'aspect ratio. Si disegna sopra la foto alla stessa scala (scale = larghezzaVisualizzata / 1000).

## 5. Time machine — `__tombo_history.json` (cifrato come allegato)
```json
{ "v": 1,
  "entries": [ { "id": "...", "timestamp": "ISO-8601", "userId": "...", "userEmail": "...",
                 "device": "...", "appVersion": "...", "ips": ["192.168.x.y"],
                 "reason": "before-edit|save|before-restore|merge",
                 "title": "...", "content": "markdown...", "inks": { "<inkId>": "<sha256>" } } ],
  "blobs": { "<sha256>": "<.tink in Base64>" } }
```

## 6. Raccomandazione per il rendering web
Decodificare `StrokeInputBatch` in JavaScript è la parte fragile, perché la mesh di Ink è calcolata in C++.
Opzioni:
1. **Anteprima SVG companion** (consigliata): Tombo può salvare accanto a ogni `.tink` un `<id>.svg` cifrato
   (polilinee con spessore da pressione, immagini incorporate) da mostrare sul web così com'è. Richiede una
   piccola modifica all'app (da concordare).
2. Decoder JS del protobuf Ink con rendering approssimato (polilinee, spessore da pressione).
3. Solo testo: i marcatori come segnaposto "✎ disegno", "🖼 immagine", "🎤 audio", "📍 posizione" con download dell'allegato.

## 7. Cose da NON fare lato web
- Non riscrivere `notes` cambiando i marcatori `[[...]]` né l'ordine delle righe.
- Non eliminare gli allegati riservati.
- In scrittura inviare sempre `lastKnownRevisionDate` (Tombo fa merge a tre vie in caso di conflitto) ed
  `encryptedFor`.
