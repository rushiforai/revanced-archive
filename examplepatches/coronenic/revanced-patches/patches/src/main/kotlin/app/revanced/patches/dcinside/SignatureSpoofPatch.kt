package app.revanced.patches.dcinside

import app.revanced.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.iface.ClassDef
/**
 * Defeats DCInside's signing-certificate anti-tamper so the ReVanced-rebuilt (re-signed)
 * app is accepted by both the client-side check and the server (`msign.dcinside.com`
 * `mobile_app_verification`, error 2109 "service id mismatched").
 *
 * Root cause (see local/notes/com.dcinside.md): the app reads its own signing cert via
 *   context.getPackageManager().getPackageInfo(pkg, GET_SIGNATURES).signatures[0]
 * both natively (libnative-lib.so: JNI `sh()`/`gt()` -> SHA-256 -> POST to msign) and in
 * Kotlin (AppSignatureVerifier / MainContentHelper gate). Re-signing changes that cert, so
 * every check fails and the live-best feed is blanked / realtime is rejected.
 *
 * Each reader calls `getPackageManager()` **virtually on whatever Context it is handed**, so we
 * override `getPackageManager()` on that Context's class to return a [SpoofPackageManager] whose
 * `getPackageInfo(...)` injects the ORIGINAL certificate bytes (raw bytes, not a precomputed hash,
 * so every consumer recomputes the correct digest even if DCInside changes the algorithm):
 *  - Almost every reader uses the app Context (`Application.m74553g()` == `getApplicationContext()`
 *    == the Application instance), covered by overriding `Application.getPackageManager()`.
 *  - Write activities (`PostWriteActivity`, `PumWriteActivity`) pass their own Activity instance
 *    to `Application.sh(this)`. `Activity.getPackageManager()` never dispatches to
 *    `Application.getPackageManager()`, so we also override `getPackageManager()` on the direct
 *    `android.app.Activity` subclass shared by all DCInside activities (`ComponentActivity`),
 *    covering every Activity-context signature read in one hook.
 * The proxy + spoof logic live in the extension (extensions/dcinside), prebuilt to
 * `dcinside/signature-spoof.rve` and merged by [extendWith].
 */
val spoofSignaturePatch = bytecodePatch(
    name = "Spoof signature",
    description = "Presents the original signing certificate to the app's own tamper checks " +
        "so the re-signed build passes client- and server-side verification " +
        "(fixes the blank 실시간 베스트 feed, error 2109, and the intermittent \"error\" popup on post submission).",
    use = true,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    extendWith("dcinside/signature-spoof.rve")

    apply {
        val spoof = "Lapp/revanced/extension/dcinside/SignatureSpoof;"
        val packageManager = "Landroid/content/pm/PackageManager;"

        // Add a getPackageManager() override that wraps the real PackageManager so the app's own
        // getPackageInfo(..., GET_SIGNATURES) reads the ORIGINAL certificate. Both signature readers
        // (native sh()/gt() and Kotlin AppSignatureVerifier) call getPackageManager() *virtually on
        // the Context they are handed*, so an override on that Context's class is dispatched to.
        //
        //   public PackageManager getPackageManager() {
        //       return SignatureSpoof.wrap(super.getPackageManager());
        //   }
        fun hookGetPackageManager(target: ClassDef, frameworkSuperType: String) {
            val mutableClass = classDefs.getOrReplaceMutable(target)

            // Fail loudly if the class already declares getPackageManager() instead of double-defining.
            check(mutableClass.methods.none { it.name == "getPackageManager" && it.parameters.isEmpty() }) {
                "${target.type} already declares getPackageManager(); " +
                    "spoof wiring must be revisited for this app version"
            }

            mutableClass.addPublicNoArgMethod(
                name = "getPackageManager",
                returnType = packageManager,
                registers = 2,
                smali = """
                    invoke-super { p0 }, $frameworkSuperType->getPackageManager()$packageManager
                    move-result-object v0
                    invoke-static { v0 }, $spoof->wrap($packageManager)$packageManager
                    move-result-object v0
                    return-object v0
                """,
            )
        }

        // App-Context path: Application.getApplicationContext() returns `this`, so overriding
        // Application.getPackageManager() covers every app-context read in one hook.
        val appClass = classDefs["Lcom/dcinside/app/Application;"]
            ?: error("Lcom/dcinside/app/Application; not found — target app changed")
        hookGetPackageManager(appClass, "Landroid/app/Application;")

        // Activity-Context path: walk PostWriteActivity's superclass chain to the direct
        // android.app.Activity subclass (ComponentActivity, obfuscated in 5.3.32+), verifying no
        // class along the chain overrides getPackageManager(). This covers PostWriteActivity,
        // PumWriteActivity, and any other DCInside Activity passing `this` to Application.sh(this).
        var current = classDefs["Lcom/dcinside/app/write/PostWriteActivity;"]
            ?: error("Lcom/dcinside/app/write/PostWriteActivity; not found — target app changed")
        while (current.superclass != "Landroid/app/Activity;") {
            check(current.methods.none { it.name == "getPackageManager" && it.parameterTypes.isEmpty() }) {
                "${current.type} overrides getPackageManager(); spoof wiring must be revisited"
            }
            val parentType = current.superclass
                ?: error("${current.type} does not inherit from Landroid/app/Activity;")
            current = classDefs[parentType]
                ?: error("$parentType not found while walking PostWriteActivity superclass chain")
        }
        hookGetPackageManager(current, "Landroid/app/Activity;")
    }
}
