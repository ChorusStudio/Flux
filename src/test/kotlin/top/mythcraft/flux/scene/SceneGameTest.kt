package top.mythcraft.flux.scene

import net.fabricmc.fabric.api.gametest.v1.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Display
import net.minecraft.world.phys.Vec3
import top.mythcraft.flux.scene.backend.FluxCommandBuffer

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
    fun sharedVisibility(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val a = helper.viewerAt(center)
        val b = helper.viewerAt(center)
        val c = helper.viewerAt(center)
        val scene = FluxScene("group")
        val orientation = FluxCanvas.STANDARD_ORIENTATION
        var draws = 0
        fun shared(players: List<ServerPlayer>, label: String?) {
            scene.viewGroup("team", players, center, orientation) {
                draws++
                if (label != null) text("label", label)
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
            check(draws == 1 && a.tracks(original) && b.tracks(original) && !c.tracks(original))
            shared(listOf(b, c), "two")
        }
        helper.runAfterDelay(5) {
            check(displays().single() === original && original.text.string == "two")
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
            check(displays().single() === original && original.text.string == "reused")
            check(a.tracks(original) && b.tracks(original) && !c.tracks(original))
            check(draws == 5)
            shared(emptyList(), "unused")
        }
        helper.runAfterDelay(9) {
            check(original.isRemoved && draws == 5)
            scene.destroy()
            helper.succeed()
        }
    }

    @GameTest
    fun overlappingGroups(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val a = helper.viewerAt(center)
        val b = helper.viewerAt(center)
        val scene = FluxScene("layers")
        val orientation = FluxCanvas.STANDARD_ORIENTATION
        val commands = FluxCommandBuffer()
        fun flush() {
            scene.render(commands)
            commands.flush()
        }
        helper.runAfterDelay(3) {
            a.receiveChunks()
            b.receiveChunks()
            scene.viewGroup("team", listOf(a), center, orientation) { text("id", "old") }
            flush()
            scene.viewGroup("team", listOf(a, b), center, orientation) { text("id", "new") }
            scene.viewGroup("other", listOf(b), center, orientation) { text("id", "other") }
            scene.view(a, center, orientation) { text("id", "personal") }
            flush()
            val displays = helper.level.getEntitiesOfClass(Display.TextDisplay::class.java, a.boundingBox.inflate(1.0))
            val team = displays.single { it.text.string == "new" }
            check(displays.filter { a.tracks(it) }.map { it.text.string }.toSet() == setOf("new", "personal"))
            check(displays.filter { b.tracks(it) }.map { it.text.string }.toSet() == setOf("new", "other"))

            // 在原版下一次 tick 前检查新观众的配对数据，避免旧缓存被后续同步掩盖。
            val tracker = checkNotNull(helper.level.chunkSource.chunkMap.entityMap.get(team.id))
            val labels = mutableListOf<String>()
            tracker.serverEntity.sendPairingData(b) { packet ->
                if (packet is ClientboundSetEntityDataPacket) {
                    for (entry in packet.packedItems) (entry.value as? Component)?.let { labels.add(it.string) }
                }
            }
            check("new" in labels && "old" !in labels)
            flush()
            check(displays.all { it.isRemoved })
            scene.destroy()
            helper.succeed()
        }
    }

    @GameTest
    fun personalVisibility(helper: GameTestHelper) {
        val center = helper.absoluteVec(Vec3(3.0, 2.0, 3.0))
        val viewer = helper.viewerAt(center)
        val other = helper.viewerAt(center)
        val scene = FluxScene("personal")
        fun draw() = scene.view(viewer, center, FluxCanvas.STANDARD_ORIENTATION) {
            text("label", "private")
            itemDisplay("plane", 1f, 1f, FluxColor(255, 255, 255, 255))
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
            scene.destroy()
            helper.runAfterDelay(1) {
                check(displays.all { it.isRemoved })
                helper.succeed()
            }
        }
    }
}
