package app.revanced.patches.dcinside

import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableClassDef
import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableMethod
import app.revanced.patcher.extensions.addInstructions
import app.revanced.patcher.extensions.instructions
import app.revanced.patcher.patch.BytecodePatchContext
import app.revanced.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.Reference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import org.w3c.dom.Document
import org.w3c.dom.Element

internal const val DCINSIDE_PACKAGE = "com.dcinside.app.android"
/**
 * Removes dangling `res-auto` XML attributes whose definitions were stripped from `attrs.xml` by
 * AGP resource shrinking.
 *
 * Starting in 5.3.32, AGP strips unused `<attr>` entries from `resources.arsc` (e.g.
 * `app:deletable` on `MenuPageIndicator` in `res/layout/view_menu_recents.xml`) while leaving the
 * attribute in compiled layout XMLs. The Android runtime ignores unknown attributes, but
 * `aapt2 link` fails as soon as any resource patch re-links the APK.
 */
val fixDanglingAttributesResourcePatch = resourcePatch(
    name = "Fix dangling resource attributes",
    description = "Removes res-auto attributes stripped from attrs.xml that break aapt2 resource linking.",
    use = false,
) {
    compatibleWith(DCINSIDE_PACKAGE)

    apply {
        val resDir = get("res", copy = false)
        if (!resDir.isDirectory) return@apply

        val attrNameRegex = Regex("""<attr\b[^>]*\bname="([^"]+)"""")
        val publicAttrRegex1 = Regex("""<public\b[^>]*\btype="attr"[^>]*\bname="([^"]+)"""")
        val publicAttrRegex2 = Regex("""<public\b[^>]*\bname="([^"]+)"[^>]*\btype="attr"""")

        val declaredAttrs = hashSetOf<String>()
        resDir.listFiles()
            ?.filter { it.isDirectory && (it.name == "values" || it.name.startsWith("values-")) }
            ?.forEach { valuesDir ->
                valuesDir.resolve("attrs.xml").takeIf { it.isFile }?.readText()?.let { text ->
                    attrNameRegex.findAll(text).forEach { declaredAttrs += it.groupValues[1] }
                }
                valuesDir.resolve("public.xml").takeIf { it.isFile }?.readText()?.let { text ->
                    publicAttrRegex1.findAll(text).forEach { declaredAttrs += it.groupValues[1] }
                    publicAttrRegex2.findAll(text).forEach { declaredAttrs += it.groupValues[1] }
                }
            }
        if (declaredAttrs.isEmpty()) return@apply

        val resAutoNs = "http://schemas.android.com/apk/res-auto"
        val nsPrefixRegex = Regex("""xmlns:([A-Za-z0-9_]+)="$resAutoNs"""")

        resDir.listFiles()
            ?.filter {
                it.isDirectory &&
                    it.name != "values" && !it.name.startsWith("values-") &&
                    it.name != "raw" && !it.name.startsWith("raw-")
            }
            ?.forEach { subDir ->
                subDir.listFiles()
                    ?.filter { it.isFile && it.extension.equals("xml", ignoreCase = true) }
                    ?.forEach { xmlFile ->
                        val text = xmlFile.readText()
                        if (resAutoNs !in text) return@forEach

                        val dangling = hashSetOf<String>()
                        for (prefixMatch in nsPrefixRegex.findAll(text)) {
                            val prefix = prefixMatch.groupValues[1]
                            val useRegex = Regex("""\b${Regex.escape(prefix)}:([A-Za-z0-9_]+)\s*=""")
                            for (attrMatch in useRegex.findAll(text)) {
                                val localName = attrMatch.groupValues[1]
                                if (localName !in declaredAttrs) {
                                    dangling += "$prefix:$localName"
                                }
                            }
                        }
                        if (dangling.isEmpty()) return@forEach

                        document("res/${subDir.name}/${xmlFile.name}").use { doc ->
                            val nodes = doc.getElementsByTagName("*")
                            for (i in 0 until nodes.length) {
                                val element = nodes.item(i) as Element
                                for (attr in dangling) {
                                    if (element.hasAttribute(attr)) {
                                        element.removeAttribute(attr)
                                    }
                                }
                            }
                        }
                    }
            }
    }
}

internal fun Element.androidAttr(name: String, value: String) = setAttribute("android:$name", value)

internal fun Element.appAttr(name: String, value: String) = setAttribute("app:$name", value)

/**
 * Finds the first element with the given resource id name.
 *
 * apktool decodes ids as `@id/...` while jadx shows `@+id/...`, and Patcher's DOM parser is not
 * namespace-aware, so match the attribute value after the last `/`.
 */
internal fun Document.elementById(id: String, tagName: String = "*"): Element? {
    val nodes = getElementsByTagName(tagName)
    for (i in 0 until nodes.length) {
        val element = nodes.item(i) as Element
        if (element.getAttribute("android:id").substringAfterLast('/') == id) {
            return element
        }
    }
    return null
}

internal fun Document.addManifestActivity(
    name: String,
    exported: Boolean = false,
    theme: String? = null,
) {
    val application = getElementsByTagName("application").item(0) as Element
    val activity = createElement("activity").apply {
        androidAttr("name", name)
        if (theme != null) androidAttr("theme", theme)
        androidAttr("exported", exported.toString())
    }
    application.appendChild(activity)
}

internal data class MethodSignature(
    val definingClass: String,
    val name: String,
    val parameterTypes: List<String>,
    val returnType: String,
)

internal fun Method.parameterTypeNames(): List<String> = parameterTypes.map(CharSequence::toString)

internal fun Method.signature(): MethodSignature =
    MethodSignature(definingClass, name, parameterTypeNames(), returnType)

internal fun MethodReference.signature(): MethodSignature =
    MethodSignature(definingClass, name, parameterTypes.map(CharSequence::toString), returnType)

internal fun Method.invokeOpcode(): String =
    if (AccessFlags.PRIVATE.isSet(accessFlags)) "invoke-direct" else "invoke-virtual"

internal fun Method.references(): Sequence<Reference> =
    implementation?.instructions?.asSequence()
        ?.mapNotNull { (it as? ReferenceInstruction)?.reference }
        ?: emptySequence()

internal fun Method.invokes(classType: String, methodName: String): Boolean =
    references().any { ref ->
        ref is MethodReference && ref.definingClass == classType && ref.name == methodName
    }

internal fun Method.invokes(signature: MethodSignature): Boolean =
    references().any { ref -> ref is MethodReference && ref.signature() == signature }

internal fun Method.referencesString(value: String): Boolean =
    references().any { ref -> ref is StringReference && ref.string == value }

internal fun Method.referencesClass(classType: String): Boolean =
    references().any { ref ->
        when (ref) {
            is TypeReference -> ref.type == classType
            is MethodReference -> ref.definingClass == classType
            is FieldReference -> ref.definingClass == classType
            else -> false
        }
    }

internal fun BytecodePatchContext.singleClass(
    what: String,
    predicate: (ClassDef) -> Boolean,
): ClassDef {
    val matches = classDefs.filter(predicate)
    return matches.singleOrNull()
        ?: error("expected exactly one $what, found ${matches.size} ${matches.map { it.type }}")
}

internal fun BytecodePatchContext.singleMethod(
    what: String,
    predicate: (ClassDef, Method) -> Boolean,
): Pair<ClassDef, Method> {
    val matches = classDefs.flatMap { classDef ->
        classDef.methods.filter { predicate(classDef, it) }.map { classDef to it }
    }
    return matches.singleOrNull()
        ?: error(
            "expected exactly one $what, found ${matches.size} " +
                "${matches.map { (c, m) -> "${c.type}->${m.name}" }}",
        )
}
internal fun MutableClassDef.findMethod(method: Method): MutableMethod {
    val target = method.signature()
    return methods.single { it.signature() == target }
}

internal fun MutableClassDef.addPublicNoArgMethod(
    name: String,
    returnType: String,
    registers: Int,
    smali: String,
) {
    val method = MutableMethod(
        ImmutableMethod(
            type,
            name,
            emptyList(),
            returnType,
            AccessFlags.PUBLIC.value,
            null,
            null,
            ImmutableMethodImplementation(registers, emptyList(), null, null),
        ),
    )
    method.addInstructions(0, smali)
    methods.add(method)
}

/**
 * Inserts [smali] immediately before every `return-void` in this method.
 *
 * R8 places cold `throw` blocks (such as ViewBinding null checks) after `return-void`, so inserting
 * at `instructions.lastIndex` would land in unreachable code.
 */
internal fun MutableMethod.insertBeforeReturnVoid(smali: String) {
    val returnIndices = instructions.withIndex()
        .filter { it.value.opcode == Opcode.RETURN_VOID }
        .map { it.index }
    check(returnIndices.isNotEmpty()) { "$definingClass->$name has no return-void instruction" }
    for (index in returnIndices.asReversed()) {
        addInstructions(index, smali)
    }
}
