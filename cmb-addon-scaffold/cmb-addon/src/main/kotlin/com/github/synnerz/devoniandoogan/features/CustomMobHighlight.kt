/*
 * CustomMobHighlight — ported from devoniandoogan 1.0.0 to run standalone against the
 * real Devonian public API on MC 26.1.2.
 *
 * REVISION 3 — this now actually builds clean with `./gradlew build` (Loom 1.17.19 +
 * Kotlin 2.4.10 + a real devonian-1.28.9.jar compile dependency pulled from Modrinth), and
 * every call below was checked against Devonian's real decompiled bytecode
 * (Feature.class, ConfigData.class, PersistentJsonClass.class, ChatUtils.class,
 * ColorEnum.class, Categories.class, IRender3D.class, BaseCommand/BaseSubCommand.class),
 * not inferred. Compiler-confirmed fixes made on top of revision 2:
 *
 *   - Feature's real constructor takes a non-null `Categories` enum, not a String. Used
 *     the short 3-arg overload: Feature(configName, description, category). "General"
 *     doesn't exist as a category — real values are GLOBAL, DUNGEONS, DUNGEON_MAP,
 *     DUNGEON_WAYPOINTS, PARTY_FINDER, F7, M7, KUUDRA, GARDEN, SLAYERS, END, DIANA, BAZAAR,
 *     Actionbar, VANILLA_TWEAKS, MISC, DEBUG. Used Categories.MISC, matching TrevorESP.
 *   - PersistentJsonClass's real constructor is (fileName: String, type: TypeToken<T>,
 *     saveBackups: Boolean = true) — it needs an explicit file name now, and `onLoadDefault()`
 *     doesn't exist on this version. `onLoad`/`onSave` are already implemented in the base
 *     class (GSON read/write) — you're not meant to override them. `data` is just nullable;
 *     you check-and-default it yourself after calling `.load()`.
 *   - Feature itself exposes a reified `on<T: Event> { event -> ... }` helper that
 *     auto-registers into `children` — used that instead of manually building
 *     EventListener + Reflection.getOrCreateKotlinClass by hand.
 *   - ChatUtils.sendMessage(Component) is a real overload — dropped the invented
 *     "sendMessageWithComponent" name from revision 1.
 *   - ConfigData<T>.get() is confirmed real (separate from the .value property), so the
 *     SETTING_X.get() calls throughout were already correct.
 *   - BaseSubCommand.suggest(name, vararg args: String) is a real vararg — needed the
 *     spread operator (`*actions`) at the call site.
 *   - Feature.onWorldChange(WorldChangeEvent) is `open`, not abstract-via-registration —
 *     needs an explicit `override` modifier, which revision 2 was missing.
 *   - BaseSubCommand's generated Brigadier tree attaches `.executes()` to *every* argument
 *     node, and each one re-fetches *all* of the subcommand's registered args from the
 *     context regardless of how many were actually typed, defaulting missing ones to ""
 *     rather than shortening the list. That means `args` handed to onCommand() is always
 *     exactly 4 entries long — a `args.size < N` presence check can never fire. Argument
 *     validation below checks for blank strings instead.
 *
 * `Devonian` is a Kotlin `object`; call sites in Kotlin use `Devonian.addFeatureInstance(...)`
 * directly rather than `Devonian.INSTANCE.addFeatureInstance(...)` (`.INSTANCE` is a
 * synthetic static field generated only for Java interop) — see CmbAddonInit.kt.
 *
 * Minecraft class names (Entity, LivingEntity, EntityType, Vec3, Component, Style,
 * ClickEvent, HoverEvent, BuiltInRegistries, etc.) all resolved as written on the first
 * real compile — MC 26.1.2 ships an unobfuscated client jar (Mojang dropped obfuscation
 * starting with 25w46a), so these are exactly the real Mojang names with no remap step
 * involved; see the mappings comment in build.gradle.
 *
 * IRender3D.renderWireframeBox/renderFilledBox parameter order (x, y, z, w, h, color,
 * [lineWidth], phase, translate, wz, centered) also matched what was already written here —
 * confirmed against the real interface, no changes needed.
 */
package com.github.synnerz.devoniandoogan.features

import com.github.synnerz.devonian.api.ChatUtils
import com.github.synnerz.devonian.api.events.RenderWorldEvent
import com.github.synnerz.devonian.api.events.TickEvent
import com.github.synnerz.devonian.api.events.WorldChangeEvent
import com.github.synnerz.devonian.commands.DevonianCommand
import com.github.synnerz.devonian.config.Categories
import com.github.synnerz.devonian.config.ConfigData
import com.github.synnerz.devonian.features.Feature
import com.github.synnerz.devonian.utils.ColorEnum
import com.github.synnerz.devonian.utils.PersistentJsonClass
import com.github.synnerz.devonian.utils.render.IRender3D
import com.github.synnerz.devonian.utils.render.Render3DImmediate
import com.google.gson.reflect.TypeToken
import com.mojang.brigadier.context.CommandContext
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.HoverEvent
import net.minecraft.network.chat.MutableComponent
import net.minecraft.network.chat.Style
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.LivingEntity
import java.awt.Color
import java.util.Locale

object CustomMobHighlight : Feature(
    "customMobHighlight",
    "Highlights custom mobs based on name or type with individual colors",
    Categories.MISC
) {

    // ---- config ----
    private val SETTING_LINE_WIDTH: ConfigData.Slider<Double> =
        addSlider("lineWidth", 3.0, 0.0, 10.0, "", "Mob Line Width")
    private val SETTING_FILL_ALPHA: ConfigData.DecimalSlider<Double> =
        addDecimalSlider("fillAlpha", 0.3, 0.0, 1.0, "", "Mob Fill Alpha")
    private val SETTING_PHASE: ConfigData.Switch =
        addSwitch("phase", true, "Render through walls", "Phase Rendering")
    // entitiesForRendering() (used in onTick below) just iterates whatever entities the
    // client currently knows about — it has no distance cap of its own, so 50 here was
    // purely our own config ceiling, not a real limit imposed by the game. Raised it; the
    // actual ceiling from here is whatever the server sends you data for, which this mod
    // has no control over.
    private val SETTING_SCANNER_DISTANCE: ConfigData.Slider<Double> =
        addSlider("scannerDistance", 10.0, 1.0, 256.0, "", "Debug Scanner Distance")
    private val SETTING_DEBUG_MODE: ConfigData.Switch =
        addSwitch("debugMode", false, "Show debug info for nearby entities", "Debug Mode")

    // ---- persisted data: mob name/type -> chosen color ----
    // Real PersistentJsonClass ctor: (fileName, TypeToken<T>, saveBackups = true). No
    // onLoadDefault hook in this version — `data` just stays null if the file doesn't
    // exist yet, so we default it ourselves right after loading (see initialize()).
    private val mobNames: MutableMap<String, ColorEnum> = linkedMapOf()
    private val mobNamesData = PersistentJsonClass(
        "customMobHighlightNames",
        object : TypeToken<Map<String, String>>() {}
    )

    private val mobTypes: MutableMap<String, ColorEnum> = linkedMapOf()
    private val mobTypesData = PersistentJsonClass(
        "customMobHighlightTypes",
        object : TypeToken<Map<String, String>>() {}
    )

    private data class MobData(val color: Color)

    private val highlighted: MutableList<Pair<LivingEntity, MobData>> = mutableListOf()
    private var tickCounter: Int = 0
    private val loggedDebugIds: MutableSet<Int> = linkedSetOf()
    private var copyModeEnabled: Boolean = false

    // ---- persistence helpers ----

    private fun loadMapsFromData() {
        mobNames.clear()
        mobNamesData.data?.forEach { (name, colorStr) ->
            parseColor(colorStr)?.let { mobNames[name] = it }
        }
        mobTypes.clear()
        mobTypesData.data?.forEach { (type, colorStr) ->
            parseColor(colorStr)?.let { mobTypes[type] = it }
        }
    }

    // `highlighted` holds a MobData *snapshot* captured once per entity, and addHighlight()
    // skips re-adding an entity that's already present — so an entity that's already
    // highlighted never picks up changes to mobNames/mobTypes on its own; it only gets
    // re-evaluated once it's actually removed from `highlighted` (which otherwise only
    // happens when it dies or unloads, per onRenderWorld's removeIf). Without clearing
    // `highlighted` here, recoloring or removing a mapping — or /dv cmb clear — would leave
    // every mob that's already on screen showing its old color/highlight indefinitely. Clear
    // it on every mutation so the next scan (within 10 ticks, per onTick) re-derives
    // everyone's highlight state from the current maps. Also clear loggedDebugIds so debug
    // logging reflects the change instead of staying silent for already-seen entity ids.
    private fun invalidateHighlights() {
        highlighted.clear()
        loggedDebugIds.clear()
    }

    private fun saveMobName(name: String, color: ColorEnum) {
        mobNames[name] = color
        (mobNamesData.data as? MutableMap<String, String>)?.put(name, color.name)
        mobNamesData.save()
        invalidateHighlights()
    }

    private fun saveMobType(type: String, color: ColorEnum) {
        mobTypes[type] = color
        (mobTypesData.data as? MutableMap<String, String>)?.put(type, color.name)
        mobTypesData.save()
        invalidateHighlights()
    }

    private fun removeMobName(name: String) {
        mobNames.remove(name)
        (mobNamesData.data as? MutableMap<String, String>)?.remove(name)
        mobNamesData.save()
        invalidateHighlights()
    }

    private fun removeMobType(type: String) {
        mobTypes.remove(type)
        (mobTypesData.data as? MutableMap<String, String>)?.remove(type)
        mobTypesData.save()
        invalidateHighlights()
    }

    private fun clearAllData() {
        mobNames.clear()
        mobTypes.clear()
        (mobNamesData.data as? MutableMap<String, String>)?.clear()
        (mobTypesData.data as? MutableMap<String, String>)?.clear()
        mobNamesData.save()
        mobTypesData.save()
        invalidateHighlights()
    }

    private fun parseColor(colorStr: String): ColorEnum? =
        try {
            ColorEnum.valueOf(colorStr.uppercase(Locale.ROOT))
        } catch (e: IllegalArgumentException) {
            null
        }

    private fun nextColor(current: ColorEnum): ColorEnum {
        val entries = ColorEnum.entries
        val nextIndex = (entries.indexOf(current) + 1) % entries.size
        return entries[nextIndex]
    }

    private fun getMobDataFromName(name: String): MobData? {
        val lower = name.lowercase(Locale.ROOT)
        for ((key, colorEnum) in mobNames) {
            if (lower.contains(key)) return MobData(colorEnum.color)
        }
        return null
    }

    private fun getMobDataFromType(type: EntityType<*>): MobData? {
        // Mojmap equivalent of the old class_1299.method_5890(type).method_12832()
        val typeName = BuiltInRegistries.ENTITY_TYPE.getKey(type).path.uppercase(Locale.ROOT)
        val colorEnum = mobTypes[typeName] ?: return null
        return MobData(colorEnum.color)
    }

    // ---- chat buttons ----

    // `copyModeEnabled` was being toggled by the "cm"/"copymode" command but nothing ever
    // read it back — both button builders always used ClickEvent.RunCommand regardless, so
    // the toggle was a confirmed no-op. Wired it in here: when enabled, buttons copy the
    // command to clipboard (ClickEvent.CopyToClipboard, a real Mojmap record type,
    // confirmed against the actual ClickEvent class) instead of running it directly.
    private fun buttonClickEvent(command: String): ClickEvent =
        if (copyModeEnabled) ClickEvent.CopyToClipboard(command) else ClickEvent.RunCommand(command)

    private fun createRemoveButton(command: String, itemName: String): Component =
        Component.literal(" §c[Remove]").withStyle {
            val action = if (copyModeEnabled) "copy" else "remove"
            it.withHoverEvent(HoverEvent.ShowText(Component.literal("§eClick to $action §f$itemName")))
                .withClickEvent(buttonClickEvent(command))
        }

    private fun createColorButton(mode: String, itemName: String, colorEnum: ColorEnum): Component {
        val label: MutableComponent = Component.literal(" §7(")
            .append(Component.literal(colorEnum.name).withStyle { it.withColor(colorEnum.color.rgb) })
            .append(Component.literal("§7)"))
        return label.withStyle {
            val hover = if (copyModeEnabled) "§eClick to copy the pickcolor command" else "§eClick to change color"
            it.withHoverEvent(HoverEvent.ShowText(Component.literal(hover)))
                .withClickEvent(buttonClickEvent("/dv cmb pickcolor $mode $itemName"))
        }
    }

    // ---- lifecycle ----

    override fun initialize() {
        mobNamesData.load()
        if (mobNamesData.data == null) mobNamesData.data = linkedMapOf()
        mobTypesData.load()
        if (mobTypesData.data == null) mobTypesData.data = linkedMapOf()
        loadMapsFromData()

        val actions = arrayOf(
            "addname", "addtype", "removename", "removetype", "pickcolor",
            "list", "colors", "clear", "copymode", "help"
        )
        val colorNames = ColorEnum.entries.map { it.name }.toTypedArray()

        // BaseSubCommand.suggest(name: String, vararg args: String) — a real vararg, not an
        // array param, confirmed decompiling BaseSubCommand.class — needs the spread operator
        // to pass our String arrays through.
        DevonianCommand.command
            .subcommand("cmb", true) { ctx, args -> onCommand(ctx, args) }
            .word("action").word("arg1").word("arg2").word("arg3")
            .suggest("action", *actions)
            .suggest("arg2", *colorNames) // color suggestions where relevant (e.g. pickcolor)

        // Feature exposes its own reified `on<T>` helper (confirmed in Feature.class) that
        // registers into `children` for you — no manual EventListener/Reflection needed.
        on<TickEvent> { onTick() }
        on<RenderWorldEvent> { onRenderWorld() }
        // onWorldChange below is an override of Feature's own open method, not a
        // separate registration — Feature dispatches to it directly.
    }

    override fun onWorldChange(event: WorldChangeEvent) {
        highlighted.clear()
        loggedDebugIds.clear()
        tickCounter = 0
    }

    private fun addHighlight(entity: LivingEntity, data: MobData) {
        val alreadyPresent = highlighted.any { it.first.id == entity.id }
        if (!alreadyPresent) highlighted.add(entity to data)
    }

    /** Periodic scan: walk loaded entities within scanner distance, tag matches by name/type. */
    private fun onTick() {
        tickCounter++
        if (tickCounter % 10 != 0) return // scan every 10 ticks, not every tick

        val world = minecraft.level ?: return
        val player = minecraft.player ?: return
        val scanDistSq = SETTING_SCANNER_DISTANCE.get() * SETTING_SCANNER_DISTANCE.get()

        for (entity: Entity in world.entitiesForRendering()) {
            if (entity !is LivingEntity) continue
            if (entity.distanceToSqr(player) > scanDistSq) continue

            val nameData = getMobDataFromName(entity.name.string)
            val typeData = getMobDataFromType(entity.type)
            val data = nameData ?: typeData ?: continue

            addHighlight(entity, data)

            if (SETTING_DEBUG_MODE.get() && loggedDebugIds.add(entity.id)) {
                ChatUtils.sendMessage(
                    "&7[Debug] Highlighting #${entity.id} (${entity.name.string}) -> ${data.color}",
                    false
                )
            }
        }
    }

    /** Render pass: draw box + tracer for everything currently in `highlighted`, then prune dead ones. */
    private fun onRenderWorld() {
        val phase = SETTING_PHASE.get()
        val lineWidth = SETTING_LINE_WIDTH.get()
        val fillAlpha = SETTING_FILL_ALPHA.get()

        for ((entity, data) in highlighted) {
            if (entity.isRemoved) continue
            val pos = entity.getPosition(minecraft.deltaTracker.getGameTimeDeltaPartialTick(false))
            val fillColor = Color(
                data.color.red, data.color.green, data.color.blue,
                (fillAlpha * 255).toInt().coerceIn(0, 255)
            )

            // Real signatures confirmed from IRender3D.class:
            //   renderWireframeBox(x, y, z, w, h, color, lineWidth, phase, translate, offset, centered)
            //   renderFilledBox(x, y, z, w, h, color, phase, translate, offset, centered)
            // Called as plain instance methods on the Render3DImmediate object (it implements
            // IRender3D) — not as static calls passing the receiver as a first argument.
            //
            // `translate` is NOT "translate to the entity" — decompiling the concrete
            // Render3DImmediate.renderWireframeBox/renderFilledBox (not just the IRender3D
            // interface) shows it's an instruction to Render3DImmediate itself: when true, it
            // pushes the PoseStack and offsets by -camera.pos before drawing, i.e. "these are
            // absolute world coordinates, please convert them to camera-relative render space
            // for me." When false, it assumes the coordinates you handed it are *already*
            // camera-relative and draws them completely unadjusted. `pos` here comes from
            // entity.getPosition(...), which is absolute world space — so this needs to be
            // `true`. Passing `false` (as originally written) rendered the raw world
            // coordinates as if they were already camera-relative, which is exactly why the
            // boxes showed up wildly displaced instead of on the mobs.
            //
            // `wz` is a second, separate box-depth parameter (Z-axis extent, distinct from
            // `w` which is the X-axis extent) — decompiling Render3DVertex.renderFilledBox/
            // renderWireframeBox shows the far corner is literally `z + wz`. Passing 0.0
            // (as originally written) collapses the box to a zero-depth flat plane on the Z
            // axis — on top of being in the wrong place, it was also nearly invisible
            // edge-on from most angles. Minecraft entity hitboxes are square in the
            // horizontal plane (EntityDimensions has one `width` used for both X and Z), so
            // `wz` should just be `bbWidth` again, same as `w`.
            Render3DImmediate.renderWireframeBox(
                pos.x, pos.y, pos.z,
                entity.bbWidth.toDouble(), entity.bbHeight.toDouble(),
                data.color, lineWidth, phase, true, entity.bbWidth.toDouble(), true
            )
            Render3DImmediate.renderFilledBox(
                pos.x, pos.y, pos.z,
                entity.bbWidth.toDouble(), entity.bbHeight.toDouble(),
                fillColor, phase, true, entity.bbWidth.toDouble(), true
            )
        }

        highlighted.removeIf { it.first.isRemoved || it.first.isDeadOrDying }
    }

    // ---- command handling ----

    private fun printHelp() {
        ChatUtils.sendMessage(
            "&b/dv cmb addname <name> <color> &7- highlight mobs whose name contains <name>\n" +
                "&b/dv cmb addtype <type> <color> &7- highlight all mobs of entity type <type>\n" +
                "&b/dv cmb removename <name> &7- stop highlighting that name\n" +
                "&b/dv cmb removetype <type> &7- stop highlighting that type\n" +
                "&b/dv cmb pickcolor <name|type> <item> &7- cycle that item's color (also bound to the [change color] button in &b/dv cmb list&7)\n" +
                "&b/dv cmb list &7- list all saved highlights\n" +
                "&b/dv cmb colors &7- list available colors\n" +
                "&b/dv cmb clear &7- clear all saved highlights\n" +
                "&b/dv cmb copymode &7- toggle whether list buttons copy or run the command",
            false
        )
    }

    // NOTE on args shape — confirmed by decompiling BaseSubCommand.class: every declared
    // word()/etc. node gets its own `.executes()`, and each one fetches *all* of this
    // subcommand's registered args from the Brigadier context, catching
    // IllegalArgumentException for ones the player didn't actually type and defaulting
    // those to "". That means `args` here is always exactly 4 entries long (action, arg1,
    // arg2, arg3) regardless of how much the player typed — a size check like
    // `args.size < 3` can never be true and silently does nothing. Presence has to be
    // checked with a blank/empty check on the individual slots instead. `args.isEmpty()`
    // is still correct for the true zero-argument case ("/dv cmb" alone), since that one
    // goes through the subcommand's own isOptional-driven executes() with emptyList().
    private fun onCommand(ctx: CommandContext<FabricClientCommandSource>, args: List<Any?>): Int {
        if (args.isEmpty()) {
            printHelp()
            return 1
        }

        val commandMode = (args[0] as? String).orEmpty().lowercase(Locale.ROOT)
        val arg1 = (args.getOrNull(1) as? String).orEmpty()
        val arg2 = (args.getOrNull(2) as? String).orEmpty()

        if (SETTING_DEBUG_MODE.get()) {
            val typed = args.mapNotNull { (it as? String)?.takeIf { s -> s.isNotBlank() } }
            ChatUtils.sendMessage("&7[Debug] Command: /dv cmb ${typed.joinToString(" ")}", false)
        }

        when (commandMode) {
            "cm", "copymode" -> {
                copyModeEnabled = !copyModeEnabled
                ChatUtils.sendMessage(
                    "&bCopy Mode: " + if (copyModeEnabled) "&aEnabled (buttons copy)" else "&cDisabled (buttons run)",
                    true
                )
            }

            "addname" -> {
                if (arg1.isBlank() || arg2.isBlank()) { ChatUtils.sendMessage("&cUsage: /dv cmb addname <name> <color>", false); return 0 }
                val name = arg1.lowercase(Locale.ROOT)
                val color = parseColor(arg2)
                if (color == null) { ChatUtils.sendMessage("&cUnknown color, see /dv cmb colors", false); return 0 }
                saveMobName(name, color)
                ChatUtils.sendMessage("&aNow highlighting names containing '&f$name&a' in &f${color.name}", false)
            }

            "addtype" -> {
                if (arg1.isBlank() || arg2.isBlank()) { ChatUtils.sendMessage("&cUsage: /dv cmb addtype <type> <color>", false); return 0 }
                val type = arg1.uppercase(Locale.ROOT)
                val color = parseColor(arg2)
                if (color == null) { ChatUtils.sendMessage("&cUnknown color, see /dv cmb colors", false); return 0 }
                saveMobType(type, color)
                ChatUtils.sendMessage("&aNow highlighting type '&f$type&a' in &f${color.name}", false)
            }

            "removename" -> {
                if (arg1.isBlank()) { ChatUtils.sendMessage("&cUsage: /dv cmb removename <name>", false); return 0 }
                removeMobName(arg1.lowercase(Locale.ROOT))
                ChatUtils.sendMessage("&aRemoved.", false)
            }

            "removetype" -> {
                if (arg1.isBlank()) { ChatUtils.sendMessage("&cUsage: /dv cmb removetype <type>", false); return 0 }
                removeMobType(arg1.uppercase(Locale.ROOT))
                ChatUtils.sendMessage("&aRemoved.", false)
            }

            // The "change color" button built in createColorButton() sends
            // "/dv cmb pickcolor <name|type> <item>" as its click command, but there was no
            // handler for it here — it fell through to `else -> printHelp()`, i.e. the
            // button was completely dead. Cycles to the next ColorEnum value, wrapping
            // around, which is what the button's hover text ("Click to change color")
            // already claimed it would do.
            "pickcolor" -> {
                if (arg1.isBlank() || arg2.isBlank()) { ChatUtils.sendMessage("&cUsage: /dv cmb pickcolor <name|type> <item>", false); return 0 }
                when (arg1.lowercase(Locale.ROOT)) {
                    "name" -> {
                        val current = mobNames[arg2] ?: run { ChatUtils.sendMessage("&cNo saved name '&f$arg2&c'.", false); return 0 }
                        val next = nextColor(current)
                        saveMobName(arg2, next)
                        ChatUtils.sendMessage("&aChanged '&f$arg2&a' to &f${next.name}", false)
                    }
                    "type" -> {
                        val current = mobTypes[arg2] ?: run { ChatUtils.sendMessage("&cNo saved type '&f$arg2&c'.", false); return 0 }
                        val next = nextColor(current)
                        saveMobType(arg2, next)
                        ChatUtils.sendMessage("&aChanged '&f$arg2&a' to &f${next.name}", false)
                    }
                    else -> ChatUtils.sendMessage("&cUsage: /dv cmb pickcolor <name|type> <item>", false)
                }
            }

            "list" -> {
                if (mobNames.isEmpty() && mobTypes.isEmpty()) {
                    ChatUtils.sendMessage("&7No custom highlights saved.", false)
                } else {
                    mobNames.forEach { (name, color) ->
                        ChatUtils.sendMessage(
                            Component.literal("&7- name '$name'")
                                .append(createColorButton("name", name, color))
                                .append(createRemoveButton("/dv cmb removename $name", name))
                        )
                    }
                    mobTypes.forEach { (type, color) ->
                        ChatUtils.sendMessage(
                            Component.literal("&7- type '$type'")
                                .append(createColorButton("type", type, color))
                                .append(createRemoveButton("/dv cmb removetype $type", type))
                        )
                    }
                }
            }

            "colors" -> {
                ChatUtils.sendMessage("&7Available colors: " + ColorEnum.entries.joinToString(", ") { it.name }, false)
            }

            "clear" -> {
                clearAllData()
                ChatUtils.sendMessage("&aCleared all custom highlights.", false)
            }

            "help" -> printHelp()

            else -> printHelp()
        }

        return 1
    }
}
