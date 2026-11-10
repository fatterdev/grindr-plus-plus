# LSPatch in-place (`--injectdex`) su Grindr 187695 / 26.20.0

- **Data:** 2026-11-10
- **Branch:** `only-local/lspatch-inplace` (worktree `grindr-plus-plus-lspatch`, base
  `only-local/two-client-triangulation` @ `fb022dd`)
- **Device:** P30 `DUM0220A15002609`, Android 10 / SDK 29, arm64-v8a, rootless + Shizuku 13.6.0
- **Host bundle:** `gplay-187695-sdk29.zip`, SHA-256
  `76add7f4e354a74827613bcde8abf599a50c26eb4d973475343cbe43bb846cbb`
  (base 71 117 600 B + arm64 24 962 889 B + xxhdpi 9 299 161 B, `versionCode=187695`,
  `versionName=26.20.0`, manifest `minSdk=26`)
- **LSPatch:** integrato `app/libs/lspatch.jar`, v1.2-487, API 102, core `canary-3106`
- **Esito:** **negativo**. `--injectdex` non cambia il crash PairIP; introduce inoltre una
  regressione nel bootstrap LSPatch/Vector. Nessun bypass PairIP.

## Ipotesi

Il report fase-2 (`docs/lab/pairip/PHASE2_194910.md` §4, §6.1) propone:

> il VM PairIP legge il DEX da `sourceDir`; con `assets/lspatch/origin.apk` embed il wrapper
> contiene solo il loader, con in-place il DEX resta nel wrapper.

L'ipotesi è che `--injectdex` mantenga i `classes*.dex` reali nel wrapper, cambiando ciò che il
VM nativo vede tramite `sourceDir`, e che questo basti a superare il SIGSEGV in
`libpairipcore.so`.

## Implementazione lab-only

Flag `injectDex` (default `false`, prodotto invariato):

- `PatchBackend.patch(..., injectDex: Boolean = false, ...)`
- `MorpheOrchestrator.patchForInstall` / `patchForInstallFromDir`
- `PatchApkStep(..., injectDex = false, ...)`
- `Installation.installLabBundleAsClone(..., injectDex = false, ...)` (solo lab)
- `LabCloneActivity` legge l'extra booleano `inject_dex` e lo passa al backend.

Con `injectDex=true` il backend aggiunge `--injectdex` alla CLI LSPatch già usata dal prodotto:

```text
LSPatch(
  base.apk-signed.apk, config.xxhdpi...-signed.apk, config.arm64_v8a...-signed.apk,
  "-o", LSPatchOutput,
  "-l", "1",
  "-f", "-v",
  "-m", embed-debug.apk,
  "-k", keystore, <pw>, <alias>, <pw>,
  "--injectdex"
)
```

La CLI v1.2-487 espone l'opzione:

```text
--injectdex
  Inject directly the loder dex file into the original application package
  Default: false
```

Build sotto lock `gradle`, JDK 17 (JBR):

```text
.\gradlew.bat :app:assembleMorpheDebug :app:assembleEmbedDebug :app:testMorpheDebugUnitTest
BUILD SUCCESSFUL
```

## Comandi

Install del Manager debug sul P30 (stessa firma debug, `install -r`, nessun uninstall):

```text
adb -s DUM0220A15002609 install -r \
  app/build/outputs/apk/morphe/debug/gpp_v5.0.0-dev-fb022dd-morphe-debug.apk
```

Push di bundle e payload embed nella external files dir del Manager:

```text
adb -s DUM0220A15002609 push gplay-187695-sdk29.zip \
  /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/
adb -s DUM0220A15002609 push gpp_v5.0.0-dev-fb022dd-embed-debug.apk \
  /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-debug.apk
```

Clone in-place (V1):

```text
adb -s DUM0220A15002609 shell am start \
  -n dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.LabCloneActivity \
  --es bundle /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/gplay-187695-sdk29.zip \
  --es mod /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-debug.apk \
  --es label lspatch-inplace-187695 \
  --ez inject_dex true
```

Controllo A/B (V0, stesso bundle, `--injectdex` assente):

```text
adb -s DUM0220A15002609 shell am start \
  -n dev.fatter.gpp.morphe/dev.fatter.gpp.manager.lab.LabCloneActivity \
  --es bundle /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/gplay-187695-sdk29.zip \
  --es mod /sdcard/Android/data/dev.fatter.gpp.morphe/files/lab-gplay/embed-debug.apk \
  --es label control-noinjectdex-187695 \
  --ez inject_dex false
```

L'installazione passa dal `PackageInstaller` di sistema: conferma utente + Play Protect
("Analizza l'app" → "Installa"). Il log lab si ferma a
`DEBUG: Installation requires user confirmation` e non arriva a `CLONE_RESULT`: l'activity
viene fermata mentre il dialog di sistema è in foreground (stesso comportamento del run
Track B precedente). L'installazione è stata verificata con `dumpsys package`:

```text
com.grindrapp.android.plus  versionCode=187695  versionName=26.20.0
minSdk=28  targetSdk=36
```

## Layout degli APK prodotti

`--injectdex` è stato applicato solo al base APK; gli split passano dal ramo `packSplit`.

| entry | injectDex (V1) | controllo (V0) |
|---|---|---|
| `classes.dex` | DEX reale Grindr (8 177 024 B) | metaloader (12 020 B) |
| `classes2.dex` … `classes11.dex` | DEX reali Grindr | assenti |
| `classes12.dex` | metaloader (12 020 B) | assente |
| `assets/lspatch/origin.apk` | presente, 71 208 007 B (stored) | presente, 71 208 007 B |
| `assets/lspatch/loader.dex` | presente, 3 646 112 B | presente |
| `assets/lspatch/modules/…payload.apk` | presente, 12 247 594 B | presente |
| `assets/lspatch/config.json` | `injectDex: true` | `injectDex: false` |

Il wrapper V1 contiene quindi i DEX reali (come richiesto dall'ipotesi), ma **contiene ancora
`assets/lspatch/origin.apk`**: LSPatch aggiunge sempre il nested zip
(`ZFile.addNestedZip(..., "assets/lspatch/origin.apk", ...)`); `--injectdex` aggiunge i DEX
all'indice del wrapper, non rimuove la copia originale. I DEX del wrapper sono link
all'interno dei dati del nested zip: V1 (85 429 836 B) e V0 (85 429 195 B) hanno praticamente
la stessa dimensione; la differenza è l'indice delle entry e ~641 B di header/config, non una
seconda copia dei DEX.

## Esito runtime

### V1 — `--injectdex` + `-m` (due run)

Il clone si installa e si avvia; il bootstrap LSPatch **non** completa:

```text
I/LSPatch: Extract original apk
I/LSPatch: hooked app initialized: android.app.LoadedApk@...
E/VectorServiceClient: Failed to link to death for service in process: com.grindrapp.android.plus
E/VectorServiceClient: java.lang.NoSuchFieldError: No static field INSTANCE of type
  Lkotlin/Unit; in class Lkotlin/Unit; ... (declaration of 'kotlin.Unit' appears in
  /data/app/com.grindrapp.android.plus-.../base.apk!classes5.dex)
    at org.matrix.vector.impl.core.VectorServiceClient.init(VectorServiceClient.kt:30)
    at org.matrix.vector.impl.core.VectorStartup.init(VectorStartup.kt:26)
    at org.matrix.vector.Startup.initXposed(Startup.java:41)
    at org.lsposed.lspatch.loader.LSPApplication.onLoad(LSPApplication.java:115)
    ...
E/VectorNative: java.lang.NoSuchMethodError: No static method
  checkNotNull(Ljava/lang/Object;)V in class Lkotlin/jvm/internal/Intrinsics; ...
  (declaration ... appears in .../base.apk!classes5.dex)
```

`LSPatch bootstrap completed` non compare: `onLoad` si interrompe in `Startup.initXposed`,
prima di `SigBypass` e `realizeLoadedApk`.

Poi il processo crasha comunque in PairIP:

| run | ora | signal | fault addr | PC | offset mappa |
|---|---|---|---|---|---|
| V1 #1 | 23:27:43.659 | SIGSEGV code 1 (SEGV_MAPERR) | `0x7cf7a00000` | `0x315e4` | `0x140d000` |
| V1 #2 | 23:29:31.582 | SIGSEGV code 2 (SEGV_ACCERR) | `0x7d58a00000` | `0x315e4` | `0x140d000` |

Backtrace (identico):

```text
#00 pc 00000000000315e4
  /data/app/com.grindrapp.android.plus-.../split_config.arm64_v8a.apk!libpairipcore.so
  (offset 0x140d000)
```

Registri V1 #1 (estratto): `x1=0x7fefda0028`, `x2=0x0dce`, `x3=0x4df86`,
`x13=0x100000001b3`, `x29=0x5b3f2180`.

### V0 — controllo senza `--injectdex` (stesso bundle, stesso `-m`)

Il bootstrap LSPatch completa regolarmente:

```text
I/LSPatch: Extract original apk
I/LSPatch: hooked app initialized: android.app.LoadedApk@...
I/LSPatch: Load modules
I/LSPatch: Modules initialized
I/LSPatch: LSPatch bootstrap completed
```

Nessun errore `VectorServiceClient` / `kotlin.Unit`. Poi lo stesso crash PairIP:

| run | ora | signal | fault addr | PC | offset mappa |
|---|---|---|---|---|---|
| V0 | 23:32:18.164 | SIGSEGV code 2 (SEGV_ACCERR) | `0x7d58a00000` | `0x315e4` | `0x140d000` |

Il crash V0 ha **stesso PC, stesso offset, stesso fault address e stessi registri** del V1 #2:
`--injectdex` non ha alcun effetto sul sito di crash PairIP.

### Perché l'ipotesi non viene realmente testata

Il loader LSPatch (`LSPApplication.createLoadedApkWithContext`) esegue, in **entrambe** le
modalità:

1. legge `assets/lspatch/origin.apk` dal wrapper;
2. estrae il base APK in `cache/lspatch/origin/<crc>.apk`;
3. assegna `ApplicationInfo.sourceDir` e `publicSourceDir` a quel file estratto;
4. solo dopo costruisce il class loader dell'app (`realizeLoadedApk`).

Quindi al momento in cui `libpairipcore.so` viene caricato, `sourceDir` punta **sempre** alla
copia originale estratta, non al wrapper. I DEX nel wrapper (V1) non sono ciò che il VM legge
via `sourceDir`; il nested `origin.apk` è identico nei due casi. Questo spiega perché il crash
non cambia.

La regressione Vector è invece specifica di `--injectdex`: con i DEX dell'app nel wrapper, il
class loader parent-first del loader risolve `kotlin.Unit` /
`kotlin.jvm.internal.Intrinsics` dalle classi Kotlin R8 di Grindr (`base.apk!classes5.dex`)
invece che dal proprio `loader.dex`. Senza `--injectdex` il wrapper contiene solo il
metaloader, quindi il loader usa il proprio Kotlin e il bootstrap completa.

## Confronto con phase-2

| build | modalità | PC | offset mappa | fault addr |
|---|---|---|---|---|
| 194910 (phase-2) | embed classico | `0x470f4` | `0x140d000` | `0x005f5e3333841dda` |
| 187695 (Track B) | embed classico | `0x315e4` | `0x140d000` | `0x7cf3800000` (e altre ASLR) |
| 187695 (questo track) | `--injectdex` | `0x315e4` | `0x140d000` | `0x7cf7a00000` / `0x7d58a00000` |

- Il crash 187695 è nello **stesso punto logico** del 194910: offset `0x140d000` = offset
  dell'entry `libpairipcore.so` nello split arm64. Il PC diverge (`0x470f4` vs `0x315e4`)
  perché cambia la build della libreria.
- Il pattern dei registri del 187695 è stabile tra V0 e V1 (es. `x29=0x5b3f2180`,
  `x1=0x7fefd9f3b8`/`0x7fefda0028`, `x2=0x0dce`, `x3=0x4df86`): stessa sequenza di init del
  VM, indipendente dalla disposizione DEX del wrapper.
- La conclusione phase-2 resta valida: il blocker è PairIP nativo contro il runtime LSPatch,
  non il pack di decrypt né Morphe B. `--injectdex` non lo sposta.

## Varianti non eseguite (e perché)

- **`--injectdex` senza `-m`**: non eseguita. `--injectdex` + `-m` è accettato dalla CLI e
  produce un APK installabile (verificato); il fallimento runtime avviene in
  `Startup.initXposed`, prima della consegna dei moduli, ed è quindi indipendente da `-m`.
  Il crash PairIP è identico con e senza `--injectdex` a parità di `-m` (V0/V1), quindi
  togliere il modulo non isolerebbe una variabile utile.
- **Package name / firma**: non eseguite (richiedono rimozione temporanea dello stock o una
  modifica al loader; fuori scope e rischiose sul device con account condiviso).
- **Alloy runtime / Frida / lib cracked / bypass server-enforced**: non eseguiti (fuori scope,
  ADR 0009).

## Next steps

1. **Loader senza rewrite di `sourceDir`** (solo se si vuole testare davvero l'ipotesi):
   variante LSPatch che non estrae `origin.apk` e costruisce il class loader dal wrapper
   (`sourceDir` = wrapper, DEX in-place). Richiede una modifica upstream al loader, non solo
   alla CLI.
2. **Classloader del loader**: prima di qualsiasi uso di `--injectdex`, risolvere lo
   shadowing Kotlin (child-first / Kotlin shaded / separazione dei class loader). Senza
   questo, `--injectdex` rompe il bootstrap Vector anche su app non PairIP.
3. **Package-name control** (phase-2 §6.2): se si vuole escludere il rename, patch del
   manifest a `com.grindrapp.android` e install sopra lo stock rimosso temporaneamente —
   da pianificare con backup e senza perdere la sessione dello stock.
4. **VM init RE** (phase-2 §6.3): la funzione che costruisce la pointer table letta a
   `0x315e4` (187695) / `0x470f4` (194910) resta il fallback; il tombstone ha un solo frame.
5. **Prodotto**: mantenere `injectDex = false` (default). Il flag resta lab-only; non va
   esposto nella UI né attivato nel flusso `createOrUpdateGrindrPlus`.

## Artefatti lab (git-ignored, solo locali)

| Path | Contenuto |
|---|---|
| `tmp-grid-lab/lspatch-inplace/base-injectdex-187695.apk` | wrapper V1 (`injectDex: true`, DEX reali + metaloader) |
| `tmp-grid-lab/lspatch-inplace/split-arm64-injectdex-187695.apk` | split arm64 V1 |
| `tmp-grid-lab/lspatch-inplace/base-control-187695.apk` | wrapper V0 (`injectDex: false`) |
| `tmp-grid-lab/lspatch-inplace/run1-*.txt`, `run2-*.txt` | logcat + crash buffer V1 |
| `tmp-grid-lab/lspatch-inplace/control-noinjectdex-*.txt` | logcat + crash buffer V0 |
| `tmp-grid-lab/lspatch-inplace/run1-dropbox.txt` | dropbox `data_app_native_crash` (storico P30, include i crash 194910 e 187695 Track B) |
| `tmp-grid-lab/gplay-187695/p30-clone.log`, `p30-clone-crash.txt` | baseline Track B (187695 senza injectDex) |

## Ripristino P30

- Clone `com.grindrapp.android.plus` **disinstallato**.
- File lab rimossi: `lab-gplay/`, `splitApks/`, `LSPatchOutput/`, dump UI temporanei.
- Manager ripristinato a `5.0.0-dev-a687006` (stessa firma debug, `install -r`).
- Stock `com.grindrapp.android` **non toccato**: `194910 / 26.23.0`,
  `lastUpdateTime=2026-11-10 08:23:04` invariato; nessun logout, nessun login, account
  condiviso non usato.
