# API

接入步骤与完整示例见 [README](../README.md)。本页列出公共调用。请勿直接使用 `scene/backend`、`gui/backend` 与 mixin。

## 独立绘制

`top.mythcraft.flux.drawing.FluxDrawing(level)` 在所属服务器线程上同步工作，无需创建 Scene。

| 调用 | 行为 |
|---|---|
| `draw { ... }` / `draw(picture)` | 完整替换内容。同键、同物理类型原地更新，省略键退出，不跨键回收 |
| `displays` | 按声明顺序的只读 Map。旧 Map 保留成员引用，仍在用的对象会继续更新 |
| `structureVersion` | 提交成功后，有序键或对象引用变化时加一。仅改属性不变 |
| `snapshot()` | 最近一次成功声明的局部图形，可重复放置。也可以用 `top.mythcraft.flux.Flux.picture { ... }` 独立构建 |
| `clear()` / `close()` | 清空后可重画。关闭前解绑并释放旧引用，关闭后仅允许查看成员、版本、关闭状态或再次关闭 |

禁止修改借用对象或将它们加入世界。回调或几何准备失败时旧画面保留。setter 异常可能导致部分对象已更新，此时不发布新快照。下一次成功绘制会替换受损模板，外部绑定应重新检查版本。

### 外部系统借用模板

下例中的 `replace` 和 `unbind` 由下游提供。前者同步替换整组引用并释放退出的成员，后者幂等解除整组绑定。假设消费者能观察已绑定对象的属性更新。如果它只复制属性，还需要自行同步内容，不能依赖结构版本判断内容是否变化。

```kotlin
class HealthBar(
    level: ServerLevel,
    private val replace: (Map<String, Display>) -> Unit,
    private val unbind: () -> Unit,
) : AutoCloseable {
    private val drawing = FluxDrawing(level)
    private var boundVersion: Long? = null

    fun update(health: Int) {
        drawing.draw { text("hp", health.toString()) }
        val version = drawing.structureVersion
        if (version != boundVersion) {
            replace(drawing.displays)
            boundVersion = version
        }
    }

    override fun close() {
        if (drawing.isClosed) return
        unbind()
        drawing.close()
    }
}
```

在所属服务端线程调用。首次更新一定绑定。绘制或替换失败时异常向上传播，绑定版本不前移，下次重新调用 `update`。若消费者已部分替换，重试必须能覆盖部分结果。解绑失败时先保留模板，修复后重试关闭。宿主或世界更换前关闭旧实例。

### FluxCanvas

以格为单位，右、上、朝向观察者为正方向。使用稳定业务 ID，禁止空白、`/` 和 `#`。同级名称不可重复。作用域对象仅在回调期间有效。

| DSL | 行为 |
|---|---|
| `text(id, string)` / `textDisplay(id, component)` | 中心定位。支持字体、缩放、背景、透明度、对齐、阴影及穿墙 |
| `rect(id, width, height, color)` / `topLeftRect(id, x, y, width, height, color)` | 左下或左上定位，显式坐标与样式偏移相加。宽高必须为正 |
| `itemPlane(id, width, height, color)` | 原 1.x 色板平面，需要对应资源包 |
| `itemDisplay(id, stack)` | 原生物品，支持缩放和显示上下文 |
| `triangle(id, p1, p2, p3, color)` | 三个非共线点，展开为 `id#0`、`id#1`、`id#2` |
| `group(id) { ... }` / `draw(id, picture) { ... }` | 分组或嵌入，子键为 `id/child` |
| `transform { ... }` / `font(...)` / `zStep(...)` | 修改当前作用域。变换后乘，角度为度，步长默认 0 |

`FluxColor(a, r, g, b)` 各通道为 0 至 255。图元默认 `billboard = FIXED`、`interpolationTicks = 0`。

所有图元都支持亮度覆盖。文字、矩形、三角形默认全亮，`itemPlane` 默认 `Brightness(7, 7)`，`itemDisplay` 默认跟随环境光。

```kotlin
rect("panel", 2f, 1f, color) { fullBright = false }
text("label", "Hello") { brightnessOverride = Brightness(10, 5) }
itemDisplay("icon", stack) { fullBright = true }
```

`net.minecraft.util.Brightness(block, sky)` 的方块光和天空光均须在 0 至 15 之间。`fullBright` 仅在覆盖值为 (15, 15) 时返回 true。设置 true 强制全亮，设置 false 等同于 `brightnessOverride = null`，会清除自定义值。两种写法以最后一次赋值为准。

客户端在展示实体所在位置采样环境光。Scene 可能复用旧锚点，仅通过变换移动图形，因此取光位置可能与画面位置不同。仅修改亮度不会改变 Drawing 的 `structureVersion`。

独立绘制和场景 DSL 自动使用所属世界的注册表。单独构建含注册表引用的图形时使用 `Flux.picture(level.registryAccess()) { ... }`。富文本和物品栈中覆盖默认值的原版持久组件由对应 codec 复制，物品模型标识符可共享。第三方组件、非持久组件和物品原型值须保持不可变。编码不受支持时绘制会失败。

## 场景

可以提前构造 `top.mythcraft.flux.scene.FluxScene(sceneId)`。首次有效放置时在服务器主线程注册，场景操作在该线程执行。每个实例独立，名称仅供日志。停服自动关闭已注册的实例，再次开服需新建。

| 调用 | 行为 |
|---|---|
| `place(id, viewer, position, orientation) { ... }` | 个人放置，按玩家 UUID 和 ID 隔离 |
| `place(id, viewers, position, orientation) { ... }` | 共享放置，观众必须同世界，去重后共用一组实体 |
| `place(id, viewer(s), position, picture, orientation)` | 直接复用局部描述，实体及插值历史仍由放置独占 |
| `remove(id)` / `remove(id, viewer)` | 取消本轮共享或个人声明 |
| `removeViewer(viewer)` / `clear()` | 撤下该玩家或全部已收集声明，后续允许重新声明 |
| `close()` | 幂等关闭，撤销授权并排队清理 |

朝向默认 `FluxOrientation.WORLD`。使用 `facing(up, normal)` 构造朝向，或用 `of(matrix)` 复制无平移和透视的矩阵。远距投影的局部偏移放在 `transform` 中。

每轮同键最后一次有效声明生效。结算开始后提交的普通声明进入下一轮。断线、重生和换世界后使用新玩家状态重新声明。单个放置回调抛错会撤下该放置。

共享放置传入 `emptyList()` 等同于 `remove(id)`，撤销本轮已有的共享声明。非空集合会过滤失效会话，若全部失效则忽略这次调用，保留本轮已有的同键声明。它不会为上一轮续期。结算时没有有效观众或没有续报会释放整个放置。仍有观众但绘制内容为空时允许保留实体池。

## 菜单

包：`top.mythcraft.flux.gui`

`content` 每一帧都会再次执行。可变状态须放入 `mutableStateOf` / `stateMapOf` / `remember`，不得保存在普通局部变量中。

| 方法 | 说明 |
| --- | --- |
| `FluxGui(player, title, rows = 6, ticking = false) { … }` | `rows` 为 `1..6`。需每 Tick 刷新时设置 `ticking = true` |
| `open()` | 打开菜单（幂等） |
| `onOpen { }` / `onClose { }` | `onClose` 在菜单被移除时触发一次 |
| `requestRender()` | 写入 `mutableStateOf` 时会自动调用 |
| `close()` | 关闭容器 |

静态菜单仅在脏标记时重绘。

### 布局

`pattern` 按字符网格映射到槽位，空格表示空槽：

```kotlin
pattern(
    "         ",
    "    B    ",
) {
    bind('B') {
        button(ItemStack(Items.LIME_DYE)) {
            left { enabled.value = !enabled.value }
        }
    }
}
```

亦可使用 `at(x, y)` / `at(slot)` 绝对定位，以及 `space` / `nextLine` 移动光标。

| 组件 | 说明 |
| --- | --- |
| `item(stack)` | 仅展示 |
| `button(stack) { left / right / shiftLeft / shiftRight / any }` | 可点击。`stepper(step, shiftStep) { delta -> }` 将左键 / 右键映射为有符号增量 |
| `slot()` / `inputSlot()` | 输入槽；`inputSlot()` 返回当前内容 |
| `slotStack(i)` | 读取指定槽位 |
| `exceptSlot(…)` / `clearExcept()` | 将槽位排除出交互 |

### 状态

`remember` / `mutableStateOf` 按调用顺序记忆。每帧顺序必须稳定；在条件分支中增减调用会导致状态错位。

```kotlin
val enabled = mutableStateOf(true)
val counts = stateMapOf(mapOf("a" to 0))
```

写入 `enabled.value` 或修改 `counts` 将触发重绘。

## 运镜

包：`top.mythcraft.flux.camera`

构造时仅创建隐身 Bat，不进入世界。spawn / discard 延迟到 `END_SERVER_TICK`。须每 Tick 调用 `camera.tick()` 以推进任务。

| 方法 | 说明 |
| --- | --- |
| `CinematicCamera(level, pose, tag = CAMERA_BAT_TAG)` | 可用 `CameraPose.of(player)` 从实体读取位姿 |
| `onSpawned { }` | 实体加入世界后执行。应在此调用 `player.setCamera(c.entity)` 与 `execute(task)` |
| `execute(task)` | 中断当前任务并启动新任务 |
| `tick()` | 推进当前任务 |
| `destroy()` | 使乘客离乘后 `discard`。不恢复玩家视角 |
| `entity` | 底层 Bat。任务中可修改位姿与速度，请勿直接 spawn / discard |

结束运镜时先调用 `player.setCamera(null)`，再调用 `destroy()`。若玩家已断线，则跳过 `setCamera`。

默认 tag 为 `flux_camera_bat`，库内 mixin 将取消该实体的 AI。使用其它 tag 时须自行禁用 AI。

### 任务

`CameraTask.tick` 返回 `true` 表示完成，随后调用 `onFinish`。被 `execute` 替换或相机销毁时调用 `onInterrupt`。二者互斥。`task.withCallback { }` 在 `onFinish` 之后追加回调。

| 任务 | 说明 |
| --- | --- |
| `FlyToTask(targetPos, durationTicks, targetYaw?, targetPitch?, lookAtTarget?, maxSpeed, easing)` | 按缓动曲线飞向目标。默认 `Easing.OUT_QUINT`、`maxSpeed = 15` |
| `FollowAndLookTask(positionProvider, lookAtProvider)` | 持续跟随并注视，直至被中断 |
| `ParabolaFlyTask(targetPos, durationTicks, arcHeight = 5.0)` | 二次贝塞尔抛物线 |

自定义任务须实现 `CameraTask`，在 `tick` 中更新 `camera.entity` 的位置、速度或朝向。可使用 `CameraMath.lookRotation`、`lerpAngleDegrees`、`velocityToward`，以及 `Easing.LINEAR` / `OUT_QUINT` / `IN_OUT_QUINT`。
