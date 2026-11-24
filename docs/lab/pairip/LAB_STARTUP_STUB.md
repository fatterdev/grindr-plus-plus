# LAB ONLY — StartupLauncher stub (Kareem/Picarica diagnostic)

**Status:** diagnostic only, never a product default. Do not ship this as a bypass claim.

## What it does

`com.pairip.StartupLauncher.launch()` is a `public static declared-synchronized` no-arg
method that calls `VMRunner.invoke("8aIgK4uyDE1ZHC20", null)`. On Grindr 194910/195444
the VM interpreter crashes during that startup program (`libpairipcore.so` SIGSEGV).

The lab stub rewrites only `StartupLauncher.launch()` to `return-void`, so the startup
VM program is not executed. Everything else stays real:

- `VMRunner` is untouched.
- `libpairipcore.so` is untouched (no stub `.so`).
- The existing `SignatureCheck.verifyIntegrity` / `LicenseClient.checkLicense` DEX
  stubs still apply.
- The versioned native decrypt pack still splices normally.

This tests whether the startup VM program is the trigger, not whether PairIP is bypassed.

## Enable a lab Manager build

Use JDK 21 (`C:\devbin\android-studio\jbr`), then:

```powershell
$env:JAVA_HOME = 'C:\devbin\android-studio\jbr'
.\gradlew.bat :app:assembleMorpheDebug "-Pgpp.pairipLabStubStartupLauncher=true"
```

Quote the `-P...` argument in PowerShell; unquoted, PowerShell can split it into a
task name.

The Gradle property becomes `BuildConfig.PAIRIP_LAB_STUB_STARTUP_LAUNCHER` and is passed
to `MorpheBPatchEngine` → `PairIpStaticDecrypt`. Omitting the property (or setting it to
`false`) keeps the product behavior: `StartupLauncher` is not rewritten.

## Verify

During Manager install, the Morphe B step logs:

```text
Morphe B PairIP LAB: StartupLauncher.launch stub enabled
Morphe B PairIP LAB: StartupLauncher.launch → return-void (VMRunner kept)
Morphe B PairIP LAB: StartupLauncher.launch stubs=1
```

The clone's `assets/grindrplus/morphe_b.json` then lists `pairip-lab-startup-stub`
under `applied`.

## Reading the result

- If the clone still dies in `libpairipcore.so` before Java PairIP logging, the startup
  program was not the only VM consumer (or the crash happens before `launch()`).
- If the native VM crash disappears but Java startup fails later with null strings /
  missing virtualized methods, that is expected: the skipped startup program normally
  fills PairIP string bags and trampoline `Method` fields. It confirms the startup
  program ran, but it is **not** a working bypass.
- A successful login/Home would be a strong signal that the startup program is
  separable from the rest of the VM; record it in the experiment log before changing
  product defaults.

## Code

- `app/src/morphe-b/java/dev/fatter/gpp/morphe/b/PairIpLabStartupStub.kt`
- `PairIpStaticDecrypt.apply(..., stubStartupLauncher = true)`
- `PairIpLabStartupStubTest` covers the DEX rewrite and the product-default no-op.
