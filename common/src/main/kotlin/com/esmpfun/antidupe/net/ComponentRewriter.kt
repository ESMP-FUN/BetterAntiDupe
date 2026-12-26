package com.esmpfun.antidupe.net

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Rebuilds chat text whose hover boxes show a marked item. Text without one is left as it is.
 * Spigot before 26.1 scrambles names here, so parts are found by their types where possible.
 */
internal class ComponentRewriter(
    val componentClass: Class<*>,
    private val nmsItemClass: Class<*>,
    private val stripItem: (Any) -> Any?,
) {
    private object None

    private class TextLayout(
        val contents: Field, val siblings: Field, val style: Field, val ctor: Constructor<*>,
        val hover: Field, val withHover: Method
    )
    private class AdventureLayout(val convert: Method, val source: Field, val ctor: Constructor<*>, val render: Method?)
    private class ArgsLayout(val key: Field, val fallback: Field, val args: Field, val ctor: Constructor<*>)
    private class TemplateLayout(val create: Method, val fromStack: Method)
    private class TypedHoverLayout(val holder: Field, val action: Field, val value: Field, val ctor: Constructor<*>)
    private class ItemInfoLayout(val getItem: Method, val ctor: Constructor<*>)
    private class RecordLayout(val fields: List<Field>, val ctor: Constructor<*>)

    private val layouts = ConcurrentHashMap<Pair<Class<*>, String>, Any>()

    /** The text a client may see, or null when nothing in it has to change. */
    fun rewrite(component: Any, locale: Locale?): Any? {
        val adventure = layout(component.javaClass, "adventure", ::adventureLayout) ?: return rewriteText(component, 0)
        rewriteText(call { adventure.convert.invoke(component) } ?: return null, 0) ?: return null
        // Paper fills in plugin translations while sending, which text rebuilt here no longer gets.
        val source = adventure.source.get(component)
        val rendered = if (adventure.render != null && locale != null) {
            call { adventure.render.invoke(null, source, locale) } ?: source
        } else source
        return rewriteText(call { adventure.convert.invoke(adventure.ctor.newInstance(rendered)) } ?: return null, 0)
    }

    private fun rewriteText(component: Any, depth: Int): Any? {
        if (depth >= MAX_DEPTH) return null
        layout(component.javaClass, "adventure", ::adventureLayout)?.let {
            return rewriteText(call { it.convert.invoke(component) } ?: return null, depth)
        }
        val text = layout(component.javaClass, "text", ::textLayout) ?: return null
        val contents = text.contents.get(component)
        val siblings = text.siblings.get(component) as? List<*> ?: return null
        val style = text.style.get(component)
        val newContents = contents?.let { rewriteContents(it, depth) }
        val newSiblings = rewriteAll(siblings, depth)
        val newStyle = style?.let { s ->
            text.hover.get(s)?.let { rewriteHover(it, depth) }?.let { call { text.withHover.invoke(s, it) } }
        }
        if (newContents == null && newSiblings == null && newStyle == null) return null
        return call {
            text.ctor.newInstance(newContents ?: contents, ArrayList(newSiblings ?: siblings), newStyle ?: style)
        }
    }

    private fun rewriteAll(parts: List<*>, depth: Int): List<Any?>? {
        var changed = false
        val out = parts.map { part ->
            val new = if (componentClass.isInstance(part)) rewriteText(part!!, depth + 1) else null
            if (new != null) changed = true
            new ?: part
        }
        return if (changed) out else null
    }

    private fun rewriteContents(contents: Any, depth: Int): Any? {
        val layout = layout(contents.javaClass, "args", ::argsLayout) ?: return null
        val args = rewriteAll((layout.args.get(contents) as? Array<*> ?: return null).asList(), depth) ?: return null
        return call { layout.ctor.newInstance(layout.key.get(contents), layout.fallback.get(contents), args.toTypedArray()) }
    }

    private fun rewriteHover(hover: Any, depth: Int): Any? {
        layout(hover.javaClass, "record", ::recordLayout)?.let { record ->
            var changed = false
            val values = record.fields.map { f ->
                val value = f.get(hover)
                val new = value?.let { rewriteHoverValue(it, depth) }
                if (new != null) changed = true
                new ?: value
            }
            return if (changed) call { record.ctor.newInstance(*values.toTypedArray()) } else null
        }
        // Before 1.21.5 a hover holds an action and its value.
        val typed = layout(hover.javaClass, "typed", ::typedHoverLayout) ?: return null
        val inner = typed.holder.get(hover) ?: return null
        val new = rewriteHoverValue(typed.value.get(inner) ?: return null, depth) ?: return null
        return call { typed.ctor.newInstance(typed.action.get(inner), new) }
    }

    private fun rewriteHoverValue(value: Any, depth: Int): Any? {
        if (nmsItemClass.isInstance(value)) return stripItem(value)
        if (componentClass.isInstance(value)) return rewriteText(value, depth + 1)
        layout(value.javaClass, "template", ::templateLayout)?.let { t ->
            val stripped = stripItem(call { t.create.invoke(value) } ?: return null) ?: return null
            return call { t.fromStack.invoke(null, stripped) }
        }
        layout(value.javaClass, "info", ::itemInfoLayout)?.let { i ->
            val stripped = stripItem(call { i.getItem.invoke(value) } ?: return null) ?: return null
            return call { i.ctor.newInstance(stripped) }
        }
        return null
    }

    private fun textLayout(cls: Class<*>): TextLayout? {
        val ctor = cls.declaredConstructors.firstOrNull {
            it.parameterCount == 3 && List::class.java.isAssignableFrom(it.parameterTypes[1])
        } ?: return null
        val (contentsType, _, styleType) = ctor.parameterTypes
        val fields = instanceFields(cls)
        val hover = instanceFields(styleType).firstOrNull { it.type.simpleName in HOVER_NAMES } ?: return null
        val withHover = styleType.declaredMethods.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.returnType == styleType && it.parameterTypes.contentEquals(arrayOf(hover.type))
        } ?: return null
        return TextLayout(
            contents = fields.firstOrNull { it.type == contentsType } ?: return null,
            siblings = fields.firstOrNull { List::class.java.isAssignableFrom(it.type) } ?: return null,
            style = fields.firstOrNull { it.type == styleType } ?: return null,
            ctor = ctor.open(), hover = hover.open(), withHover = withHover.open()
        )
    }

    private fun adventureLayout(cls: Class<*>): AdventureLayout? {
        if (cls.simpleName != "AdventureComponent") return null
        val ctor = cls.declaredConstructors.firstOrNull { it.parameterCount == 1 } ?: return null
        val type = ctor.parameterTypes[0]
        val convert = cls.declaredMethods.firstOrNull { it.name == "deepConverted" && it.parameterCount == 0 } ?: return null
        val source = instanceFields(cls).firstOrNull { it.type == type } ?: return null
        val render = runCatching {
            Class.forName(type.name.removeSuffix("text.Component") + "translation.GlobalTranslator", true, type.classLoader)
                .getMethod("render", type, Locale::class.java)
        }.getOrNull()
        return AdventureLayout(convert.open(), source, ctor.open(), render)
    }

    private fun argsLayout(cls: Class<*>): ArgsLayout? {
        val strings = instanceFields(cls).filter { it.type == String::class.java }
        val args = instanceFields(cls).firstOrNull { it.type == Array<Any?>::class.java } ?: return null
        if (strings.size != 2) return null
        val ctor = cls.declaredConstructors.firstOrNull {
            it.parameterTypes.contentEquals(arrayOf(String::class.java, String::class.java, Array<Any?>::class.java))
        } ?: return null
        return ArgsLayout(strings[0], strings[1], args, ctor.open())
    }

    private fun recordLayout(cls: Class<*>): RecordLayout? {
        if (!cls.isRecord) return null
        val fields = instanceFields(cls)
        val ctor = cls.declaredConstructors.firstOrNull { c -> c.parameterTypes.asList() == fields.map { it.type } } ?: return null
        return RecordLayout(fields, ctor.open())
    }

    private fun typedHoverLayout(cls: Class<*>): TypedHoverLayout? {
        val holder = instanceFields(cls).singleOrNull() ?: return null
        val parts = instanceFields(holder.type)
        if (parts.size != 2) return null
        val ctor = cls.declaredConstructors.firstOrNull { it.parameterCount == 2 && it.parameterTypes[0] == parts[0].type } ?: return null
        return TypedHoverLayout(holder, parts[0], parts[1], ctor.open())
    }

    private fun templateLayout(cls: Class<*>): TemplateLayout? {
        if (cls.simpleName != "ItemStackTemplate") return null
        val create = cls.declaredMethods.firstOrNull { it.name == "create" && it.parameterCount == 0 && it.returnType == nmsItemClass }
        val from = cls.declaredMethods.firstOrNull {
            it.name == "fromNonEmptyStack" && it.parameterTypes.contentEquals(arrayOf(nmsItemClass))
        }
        return TemplateLayout((create ?: return null).open(), (from ?: return null).open())
    }

    private fun itemInfoLayout(cls: Class<*>): ItemInfoLayout? {
        val get = cls.declaredMethods.firstOrNull {
            !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == nmsItemClass
        } ?: return null
        val ctor = cls.declaredConstructors.firstOrNull { it.parameterTypes.contentEquals(arrayOf(nmsItemClass)) } ?: return null
        return ItemInfoLayout(get.open(), ctor.open())
    }

    private inline fun <reified T : Any> layout(cls: Class<*>, kind: String, noinline find: (Class<*>) -> T?): T? =
        layouts.computeIfAbsent(cls to kind) { find(cls) ?: None } as? T

    private fun instanceFields(cls: Class<*>): List<Field> =
        cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }.onEach { it.isAccessible = true }

    private fun <T : java.lang.reflect.AccessibleObject> T.open(): T = apply { isAccessible = true }

    private inline fun call(block: () -> Any?): Any? = try {
        block()
    } catch (e: InvocationTargetException) {
        throw e.cause ?: e
    }

    companion object {
        private const val MAX_DEPTH = 32
        private val HOVER_NAMES = setOf("HoverEvent", "ChatHoverable")

        /** Whether [field] holds chat text, plain or optional. */
        fun holdsText(field: Field, componentClass: Class<*>): Boolean =
            field.type == componentClass ||
                (field.type == Optional::class.java && field.genericType.typeName.contains("<${componentClass.name}>"))
    }
}
