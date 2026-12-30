package top.mythcraft.flux.scene

import net.fabricmc.fabric.api.gametest.v1.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Display
import net.minecraft.world.phys.Vec3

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
