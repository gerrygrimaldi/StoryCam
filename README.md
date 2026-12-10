# StoryCam

App Android (Kotlin + Jetpack Compose + CameraX) per registrare video in stile Stories.

## Funzioni
- CameraX con `Preview` + `VideoCapture` + `ImageCapture`, legato al lifecycle; anteprima = inquadratura reale di foto e video (ViewPort)
- **Due modalità** (selettore "Storia" / "Video" in basso):
  - **Storia**: *tocco breve* = scatto di una foto; *tieni premuto* = registra video finché il dito resta giù, con zoom trascinando verso l'alto
  - **Video**: un tocco avvia la registrazione, un secondo tocco la ferma
- **Zoom fluido**: pizzica con due dita (sempre, anche durante la registrazione); lo zoom è interpolato a ogni frame
- **Grandangolo**: si parte sempre dalla fotocamera principale (1×). Facendo de-zoom sotto 1× (pizzico, trascinamento verso il basso in modalità Storia, oppure il pulsante 0.5×) si passa al grandangolo, anche mentre si registra. Se il telefono espone lo zoom < 1× sulla camera logica il passaggio è fluido; altrimenti l'app usa la fotocamera grandangolare fisica con un breve ricollegamento. Se il dispositivo non la rende disponibile alle app di terze parti, la funzione non compare
- **Cambio fotocamera anche durante la ripresa**: pulsante "↻ Gira" o doppio tap sull'anteprima. Usa le *persistent recording* di CameraX: la registrazione prosegue sulla nuova fotocamera (può esserci un breve stacco/blocco dell'immagine nel momento del cambio)
- **Selettore FPS (24/30/60) e qualità (480p/720p/1080p/4K)**: mostra solo ciò che il dispositivo supporta; se la combinazione non è accettata, fallback automatico con avviso (se il device non regge video + foto insieme, resta attivo solo il video)
- **Material You / colori dinamici (Monet)**: su Android 12+ la UI (pulsanti, selettori, avvisi, schermata di revisione) prende i colori dallo sfondo del telefono; su Android 10/11 usa una palette Material 3 scura. L'interfaccia resta scura perché si sovrappone all'anteprima della fotocamera
- **Icona adattiva** (obiettivo con punto REC) con livello monocromatico: si colora con il tema anche come *icona a tema* di Android 13+
- **Revisione rapida** per foto e video: *Rifai*, *Salva* (Pictures o Movies/StoryCam), *Condividi* (`ACTION_SEND`) e *La tua storia IG* (intent `com.instagram.share.ADD_TO_STORY`, con fallback allo share sheet se Instagram non è installato)

## Ottenere l'APK con GitHub Actions
1. Crea un repository su GitHub e carica il contenuto di questa cartella (branch `main`).
2. Vai su **Actions** → workflow **Build APK** (parte da solo a ogni push; oppure *Run workflow*).
3. A fine run scarica l'artifact **storycam-debug-apk**, estrai lo zip e installa `app-debug.apk` sul telefono (consenti l'installazione da fonti sconosciute).

Se la build fallisce, apri il log del passo *Build debug APK* e incollalo in chat.

## Build in locale
Apri la cartella in Android Studio (Hedgehog o più recente): genera da solo il Gradle wrapper. Poi *Build > Build APK(s)*.

## Note
- `minSdk` 21 (Android 5.0+). Android 4.4 non è possibile: CameraX e Jetpack Compose richiedono almeno Android 5.0. Su Android 6-9 per salvare nella galleria viene chiesto il permesso di archiviazione
- Per Instagram Stories Meta richiede l'ID app Facebook come `source_application`: inseriscilo in `app/src/main/res/values/strings.xml` (`facebook_app_id`). In debug spesso funziona anche senza.
- L'APK debug è firmato con la chiave di debug: va bene per i test, non per il Play Store.
