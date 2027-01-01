package top.mythcraft.flux.scene

import net.fabricmc.fabric.api.gametest.v1.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Brightness
import net.minecraft.world.entity.Display
import net.minecraft.world.item.Items
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import top.mythcraft.flux.drawing.FluxColor
import top.mythcraft.flux.drawing.FluxDrawing
import top.mythcraft.flux.scene.backend.FluxSceneRegistry

@Suppress("DEPRECATION") // GameTestHelper 提供的带有真实连接和追踪状态的测试玩家。
class SceneGameTest {
    private fun GameTestHelper.viewerAt(center: Vec3): ServerPlayer = makeMockServerPlayerInLevel().apply {
        setPos(center)
        level().chunkSource.move(this)
    }

    private fun ServerPlayer.receiveChunks() {
        connection.chunkSender.onChunkBatchReceivedByClient(64f)
        connection.chunkSender.sendNextChunks(this)
        val pos = chunkPosition()
        check(level().chunkSource.chunkMap.isChunkTracked(this, pos.x, pos.z)) { "Test chunk isn't tracked" }
    }

    private fun ServerPlayer.tracks(display: Display): Boolean {
        var found = false
        level().chunkSource.chunkMap.forEachEntityTrackedBy(this) { if (it === display) found = true }
        return found
    }

    @GameTest
    fun drawingBrightness(helper: GameTestHelper) {
        val white = FluxColor(255, 255, 255, 255)
        val custom = Brightness(10, 5)
        FluxDrawing(helper.level).use { drawing ->
            drawing.draw {
                rect("panel", 1f, 1f, white)
                topLeftRect("corner", 0.0, 0.0, 1f, 1f, white)
                text("label", "Hello")
                textDisplay("rich", Component.literal("Hello"))
                triangle("tip", Vector3d(), Vector3d(1.0, 0.0, 0.0), Vector3d(0.0, 1.0, 0.0), white)
                itemPlane("plane", 1f, 1f, white)
                itemDisplay("icon", Items.DIAMOND.defaultInstance)
            }
            for ((key, entity) in drawing.displays) {
                val expected = when (key) {
                    "plane" -> Brightness(7, 7)
                    "icon" -> null
                    else -> Brightness.FULL_BRIGHT
                }
                check(entity.brightnessOverride == expected) { key }
            }
            drawing.draw {
                rect("panel", 1f, 1f, white) { brightnessOverride = custom }
                itemDisplay("plane", Items.DIAMOND.defaultInstance)
                triangle("tip", Vector3d(), Vector3d(1.0, 0.0, 0.0), Vector3d(0.0, 1.0, 0.0), white) {
                    brightnessOverride = custom
                }
            }
            check(drawing.displays.getValue("plane").brightnessOverride == null)
            val nested = drawing.snapshot()
            drawing.draw { draw("copy", nested) }
            for (i in 0..2) check(drawing.displays.getValue("copy/tip#$i").brightnessOverride == custom)
            check(drawing.displays.getValue("copy/panel").brightnessOverride == custom)
        }
        helper.succeed()
    }

    @GameTest
    fun brightnessChanges(helper: GameTestHelper) {
        val white = FluxColor(255, 255, 255, 255)
        FluxDrawing(helper.level).use { drawing ->
            fun update(value: Brightness?) = drawing.draw {
                rect("panel", 1f, 1f, white) { brightnessOverride = value }
                itemDisplay("gem", Items.EMERALD.defaultInstance) { brightnessOverride = value }
            }
            update(Brightness.FULL_BRIGHT)
            val initial = drawing.displays
            val version = drawing.structureVersion
            for (value in listOf(Brightness(0, 15), Brightness(10, 5), null, Brightness.FULL_BRIGHT)) {
                update(value)
                check(drawing.structureVersion == version)
                check(
                    initial.all { (key, entity) ->
                        drawing.displays[key] === entity && entity.brightnessOverride == value
                    }
                )
            }
            val picture = drawing.snapshot()
            for (invalid in listOf(Brightness(-1, 0), Brightness(0, 16))) {
                val error = runCatching { update(invalid) }.exceptionOrNull()
                check(error is IllegalArgumentException && "panel" in error.message.orEmpty())
                check(drawing.snapshot() === picture && drawing.structureVersion == version)
            }
            drawing.draw {
                rect("panel", 1f, 1f, white) {
                    brightnessOverride = Brightness(7, 7)
                    fullBright = false
                }
            }
            check(initial.getValue("panel").brightnessOverride == null)
            drawing.draw { text("panel", "label") }
            check(initial.getValue("panel").brightnessOverride == Brightness.FULL_BRIGHT)
        }
        helper.succeed()
    }

    @GameTest
    fun drawingSnapshots(helper: GameTestHelper) {
        val drawing = FluxDrawing(helper.level)
        val source = Component.literal("one")
        drawing.draw { textDisplay("hp", source) }
        val picture = drawing.snapshot()
        val first = drawing.displays
        val label = first.getValue("hp") as Display.TextDisplay
        val version = drawing.structureVersion
        source.append(" changed")
        drawing.draw { text("hp", "two") }
        check(label.text.string == "two" && drawing.displays.getValue("hp") === label)
        check(drawing.structureVersion == version)
        drawing.draw(picture)
        check(label.text.string == "one")
        val failure = runCatching {
            drawing.draw { group("bar") { text("hp", "bad") { opacity = 256 } } }
        }.exceptionOrNull()
        check(failure is IllegalArgumentException)
        check(listOf("bar/hp", "opacity", "256").all { it in failure.message.orEmpty() }) { failure.toString() }
        check(drawing.snapshot() === picture && drawing.structureVersion == version)
        drawing.draw {
            text("title", "new")
            text("hp", "three")
        }
        check(first.keys.toList() == listOf("hp") && label.text.string == "three")
        check(drawing.structureVersion == version + 1)
        drawing.close()
        drawing.close()
        check(drawing.displays.isEmpty() && drawing.structureVersion == version + 2)
        helper.succeed()
    }

    @GameTest
    fun emptyAndInvalidAudience(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val current = helper.viewerAt(center)
        val stale = helper.viewerAt(center)
        stale.discard()
        check(stale.isRemoved)
        val draws = mutableListOf<String>()
        FluxScene("audience").use { scene ->
            scene.place("keep", listOf(current), center) { draws.add("keep") }
            scene.place("keep", listOf(stale), center) { draws.add("stale") }
            scene.place("cancel", listOf(current), center) { draws.add("cancel") }
            scene.place("cancel", emptyList(), center) { draws.add("empty") }
            scene.freeze()
            scene.render()
            check(draws == listOf("keep")) { draws.toString() }
        }
        helper.succeed()
    }

    @GameTest
    fun sharedVisibility(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val a = helper.viewerAt(center)
        val b = helper.viewerAt(center)
        val c = helper.viewerAt(center)
        val scene = FluxScene("group")
        val orientation = FluxOrientation.WORLD
        var draws = 0
        fun shared(players: List<ServerPlayer>, label: String?) {
            scene.place("team", players, center, orientation) {
                draws++
                if (label != null) {
                    text("label", label) {
                        if (label == "two") fullBright = false
                    }
                }
            }
        }
        fun displays() = helper.level.getEntitiesOfClass(Display.TextDisplay::class.java, a.boundingBox.inflate(1.0))
        lateinit var original: Display.TextDisplay
        helper.runAfterDelay(3) {
            listOf(a, b, c).forEach { it.receiveChunks() }
            shared(listOf(a, a, b), "one")
        }
        helper.runAfterDelay(4) {
            original = displays().single()
            check(draws == 1)
            check(a.tracks(original) && b.tracks(original) && !c.tracks(original))
            shared(listOf(b, c), "two")
        }
        helper.runAfterDelay(5) {
            check(displays().single() === original)
            check(original.text.string == "two")
            check(original.brightnessOverride == null)
            check(!a.tracks(original) && b.tracks(original) && c.tracks(original))
            shared(listOf(b, c), null)
        }
        helper.runAfterDelay(6) {
            shared(listOf(a, c), null)
        }
        helper.runAfterDelay(7) {
            check(original.text.string.isBlank())
            check(a.tracks(original) && !b.tracks(original) && c.tracks(original))
            shared(listOf(a, b, c), "reused")
            scene.removeViewer(c)
        }
        helper.runAfterDelay(8) {
            check(displays().single() === original)
            check(original.text.string == "reused")
            check(a.tracks(original) && b.tracks(original) && !c.tracks(original))
            check(original.brightnessOverride == Brightness.FULL_BRIGHT)
            check(draws == 5)
            shared(emptyList(), "unused")
        }
        helper.runAfterDelay(9) {
            check(original.isRemoved)
            check(draws == 5)
            scene.close()
            helper.succeed()
        }
    }

    @GameTest
    fun overlappingGroups(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val a = helper.viewerAt(center)
        val b = helper.viewerAt(center)
        val scene = FluxScene("layers")
        val orientation = FluxOrientation.WORLD

        fun flush() {
            scene.freeze()
            scene.render()
            FluxSceneRegistry.drain()
        }
        helper.runAfterDelay(3) {
            a.receiveChunks()
            b.receiveChunks()
            scene.place("team", listOf(a), center, orientation) { text("id", "old") }
            flush()
            val light = Brightness(8, 3)
            scene.place("team", listOf(a, b), center, orientation) {
                text("id", "new") { brightnessOverride = light }
            }
            scene.place("other", listOf(b), center, orientation) { text("id", "other") }
            scene.place("main", a, center, orientation) { text("id", "personal") }
            flush()
            val displays = helper.level.getEntitiesOfClass(Display.TextDisplay::class.java, a.boundingBox.inflate(1.0))
            val team = displays.single { it.text.string == "new" }
            check(displays.filter { a.tracks(it) }.map { it.text.string }.toSet() == setOf("new", "personal"))
            check(displays.filter { b.tracks(it) }.map { it.text.string }.toSet() == setOf("new", "other"))

            // 在原版下一次 tick 前检查新观众的配对数据，避免旧缓存被后续同步掩盖。
            val tracker = checkNotNull(helper.level.chunkSource.chunkMap.entityMap.get(team.id))
            val labels = mutableListOf<String>()
            var hasLight = false
            tracker.serverEntity.sendPairingData(b) { packet ->
                if (packet is ClientboundSetEntityDataPacket) {
                    if (packet.packedItems.any { it.value == light.pack() }) hasLight = true
                    for (entry in packet.packedItems) (entry.value as? Component)?.let { labels.add(it.string) }
                }
            }
            check(hasLight)
            check("new" in labels && "old" !in labels)
            flush()
            check(displays.all { it.isRemoved })
            scene.close()
            helper.succeed()
        }
    }

    @GameTest
    fun personalVisibility(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val viewer = helper.viewerAt(center)
        val other = helper.viewerAt(center)
        val scene = FluxScene("personal")
        fun draw() = scene.place("main", viewer, center, FluxOrientation.WORLD) {
            text("label", "private")
            itemPlane("plane", 1f, 1f, FluxColor(255, 255, 255, 255))
        }
        helper.runAfterDelay(3) {
            viewer.receiveChunks()
            other.receiveChunks()
            draw()
        }
        helper.runAfterDelay(4) {
            val displays = helper.level.getEntitiesOfClass(Display::class.java, viewer.boundingBox.inflate(1.0))
            check(displays.size == 2) { "Expected two displays, found ${displays.size}" }
            for (display in displays) {
                check(viewer.tracks(display)) { "Viewer did not track ${display.type}" }
                check(!other.tracks(display)) { "Non-viewer tracked ${display.type}" }
                check(!display.shouldBeSaved())
            }
            scene.close()
            helper.runAfterDelay(1) {
                check(displays.all { it.isRemoved })
                helper.succeed()
            }
        }
    }
}
