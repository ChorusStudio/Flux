# Flux 2.0 架构与 API 设计审查稿

**状态**　审查修订稿，未实现。以 Flux `perf/shared-groups` 的 `2acd240` 为起点。下文 Kotlin 签名是拟议契约，省略实现体、导入及部分限定名。示例里的业务数据由调用方提供。第 9 节列出待执行的验收与对照测试。

**设计目标**　下游只创建一个 `FluxDrawing` 就能获得一组原版 Display，并在后续绘制时原地更新它们。把这组对象交给 NameTagAPI 后，即使从 Flux 删除整个 `scene` 包，绘制和名牌更新也能继续工作。

**阅读建议**　先看第 1 节的三种调用和第 2 节的对象归属。审查绘制 API 看第 3、4 节，名牌绑定看第 5 节，场景 API 与提交顺序看第 6、7 节。第 8、9 节列出迁移和验收方法，末尾有待确认清单。

## 1. 先看调用方

### 1.1 一个独立的玩家血条

```kotlin
fun FluxCanvas.healthBar(name: String, ratio: Float, shield: Boolean) {
    val hp = ratio.coerceIn(0f, 1f)
    text("name", name) {
        y = 0.24
        scale = 0.36f
        billboard = Display.BillboardConstraints.CENTER
    }
    rect("track", 2f, 0.12f, FluxColor(180, 20, 20, 20)) {
        x = -1.0
        billboard = Display.BillboardConstraints.CENTER
    }
    if (hp > 0f) {
        rect("fill", 2f * hp, 0.12f, FluxColor(255, 70, 210, 90)) {
            x = -1.0
            z = 0.002
            billboard = Display.BillboardConstraints.CENTER
            interpolationTicks = 2
        }
    }
    if (shield) {
        text("shield", "◆") {
            x = 1.16
            billboard = Display.BillboardConstraints.CENTER
        }
    }
}

val bar = FluxDrawing(player.level())
bar.draw { healthBar("Alex", 1f, false) }
val fill = bar.displays.getValue("fill")

// 受伤事件，调用后已完成模板更新
bar.draw { healthBar("Alex", 0.65f, false) }
check(bar.displays.getValue("fill") === fill)
```

第一次绘制产生三个未入世的 `Display.TextDisplay`。第二次只改填充条的变换和必要的插值字段。调用方可以在两次绘制之间一直持有 `fill`。没有注册场景、等待 Tick、创建观众表或发送包的步骤。接入名牌的完整例子见第 5 节。

### 1.2 多人观看同一块世界面板

```kotlin
// 场景创建一次，以下 place 在每个仍需显示的 Tick 调用
val scene = FluxScene("arena")

fun tick(players: Collection<ServerPlayer>, center: Vec3, seconds: Int) {
    scene.place("timer", players, center) {
        text("remaining", seconds.toString())
    }
}
```

在同一世界内，`timer` 每轮至多执行一次绘制块，所有允许观看的玩家共用一组入世实体。观众变化与内容变化相互独立。世界位置不同的两个面板使用不同的放置 ID。

### 1.3 同一内容放在多个位置

```kotlin
val marker = Flux.picture {
    text("label", "占领点")
    rect("line", 1.6f, 0.04f, FluxColor(255, 255, 220, 80)) {
        x = -0.8
        y = -0.1
    }
}

for (point in points) {
    scene.place("point_" + point.id, players, point.position, marker)
}
```

`FluxPicture` 只保留局部绘制结果。五个位置共享一次几何构建，各自维护两个 Display。一个位置的旋转、撤下和插值历史不会影响其他位置。只需要独立绘制的调用者可以完全忽略 Picture。

### 1.4 核心设计取舍

| 决定 | 默认方案 | 代价 |
|---|---|---|
| 谁维护原版对象 | Drawing 创建对象、写属性、按键复用。Scene 决定入世和追踪 | 独立 Drawing 构造时需要 `ServerLevel` |
| 同一份画面同时用于名牌和场景 | 名牌持有原模板，场景接收 `drawing.snapshot()` 并维护自己的实体 | 两种用途同时存在时各有一套对象 |
| 谁驱动更新 | 独立绘制同步调用。场景按 Tick 声明，末尾统一提交 | 两种入口的回调时机不同 |
| 怎样感知成员变化 | 公开只读成员快照和 `structureVersion`，适配器在重绘后比较版本 | 写入方需统一经过绑定对象，首版无需公共事件系统 |

### 1.5 审查问题与验收索引

以下为基于源码和 26.4 字节码的设计审查结论。优先处理影响显示位置、观看权限和同步恢复的三项 P1。编号对应第 9.1 节，尚未执行。

| 优先级 | 需要解决的问题 | 契约章节 | 验收 |
|---|---|---|---|
| P1 | 移动时世界偏移随 Billboard 旋转 | 6.1、7.2 | S3、S6 |
| P1 | 同 UUID 重连可能继承旧会话授权 | 6.2、7.2 | S4、S7 |
| P1 | setter 已写值但通知中断，同值重试无法补发 | 3.3、5.2、7.4 | D4、N3、S5 |
| P2 | 可变输入污染旧 Picture | 4.4 | D3 |
| P2 | 关闭后仍持有旧世界，或旧绑定误摘新槽 | 3.1、5.4 | D5、N2、N4 |
| P2 | 旧方向矩阵中的平移改变追踪位置 | 4.1、8.1 | S8 |
| P2 | 下游混用不兼容主版本 | 8.3 | M1 |

## 2. 模块边界

```text
调用方 ──► FluxDrawing(level).draw { ... } ──► 未入世 Display ──► NameTagAPI 等消费者
                 │
                 └── snapshot() ──► FluxPicture ◄── Flux.picture { ... }
                                        │
调用方 ──► FluxScene.place(DSL 或 Picture) ◄┘
                 │
                 └── 每个放置实例独占一个绘制运行时 ──► 世界 Display 与原版追踪
```

两个公开模块，一份绘制实现。`scene` 依赖 `drawing`，`drawing` 不引用 `scene`、NameTagAPI、追踪器或 Flux 的 Tick 注册表。独立绘制允许使用 Minecraft 类型和服务端线程。`FluxPicture` 构建不要求世界实例，但资源和注册表仍须可用，首版不承诺后台线程安全。

| 模块及拟议包名 | 对外提供 | 内部负责 |
|---|---|---|
| `top.mythcraft.flux.drawing` | `FluxDrawing`、`FluxCanvas`、`FluxPicture`、`FluxColor`、图元配置 | 局部几何、模板创建、差量应用、变换与插值 |
| `top.mythcraft.flux.scene` | `FluxScene`、`FluxOrientation` | 放置身份、每轮声明、锚点、入世与移除、观众和追踪 |
| `top.mythcraft.flux` | `Flux.picture` 工厂、现有 Mod 入口 | 初始化各功能。独立绘制不经场景注册表 |
| `border`、`gui`、`camera` | 保留现有独立入口 | `FluxGrid` 使用新 Canvas。GUI 与 Camera 不参与 Display 生命周期 |
| 下游或可选适配模块 | 名牌绑定等 | 依赖双方公开 API，负责挂载、刷新成员和解绑 |

第一版保留单一 Mod 和构建产物。通过包依赖检查和无 Scene 注册表的测试验证独立性。暂不增加公开渲染后端 SPI、全局画面缓存、跨场景自动合并和持久化世界场景。

### 2.1 成员、放置和观看授权

| 身份 | 有效范围 | 变化后果 |
|---|---|---|
| 图元路径和部件编号 | 一次绘制中的局部成员键 | 决定下一次绘制能否沿用同一对象 |
| 放置 ID | 一个 Scene 实例内，个人入口额外包含玩家 UUID | 决定哪组世界实体延续到下一轮 |
| 观看授权 | 一个放置内的玩家 UUID、连接实例和所属 Level | 只允许当前获准的会话追踪，重连后须重新声明 |
| 名牌槽 ID 和成员键 | 一个宿主的一个 NameTagAPI 槽 | NameTagAPI 维护客户端虚拟身份，Flux 不分配虚拟 ID |

同一幅画可以反复使用 `"label"`。两个不同 Scene 即使日志名和放置 ID 一样也互不影响。`group("panel")` 只划分局部键和变换作用域，和观众分组无关。

### 2.2 对象归属

| 操作 | 独立 Drawing | Scene 内部的绘制运行时 | 外部消费者 |
|---|---|---|---|
| 创建 Display | 绘制层创建普通原版模板 | 绘制层按场景提供的内部工厂创建带可见性限制的 Display | 无需创建 |
| 写内容、局部矩阵、最终 Transformation | 绘制层，根矩阵为单位阵 | 绘制层，根矩阵来自 Scene | 只读模板，允许读取并复制同步字段 |
| 写实体位置、加入世界、追踪、移除 | 无 | Scene 独占 | 名牌系统自行管理虚拟实体 |
| 停止使用 | 调用方先解除所有绑定，再关闭 Drawing | 撤下放置或关闭 Scene，框架清理 | 解除其持有的引用 |

尽管 `Display` 是可变的，公开对象按只读借用约定使用。对外部直接 setter、`discard`、手动入世或修改返回值内部可变字段，不承诺下次 diff 能纠正。需要不同样式时改绘制输入。允许多个只读消费者共享相同模板，它们会看到相同的最终属性。

**为何不直接将公开 Drawing 转交给 Scene**　普通模板没有本分支的 `broadcastToPlayer` 限制。直接入世会绕过分组可见性，场景根变换也会污染名牌读取的局部变换。因此首版显式传 `scene.place(..., drawing.snapshot())`。只做世界渲染时直接使用 DSL 或 Picture，无需先创建模板。若以后需要零复制转交，须另行定义从创建起具备追踪约束、可撤销外部借用的独占对象。

## 3. 独立绘制 API

### 3.1 公开签名

```kotlin
class FluxDrawing(level: ServerLevel) : AutoCloseable {
    val level: ServerLevel  // 仅打开时可读，关闭时清除内部世界引用
    val displays: Map<String, Display>
    val structureVersion: Long
    val isClosed: Boolean

    fun draw(block: FluxCanvas.() -> Unit)
    fun draw(picture: FluxPicture)
    fun snapshot(): FluxPicture
    fun clear()
    override fun close()
}

object Flux {
    fun picture(block: FluxCanvas.() -> Unit): FluxPicture
}

class FluxPicture internal constructor(/* 内部局部描述 */) {
    val size: Int
}
```

- `FluxDrawing(level)` 创建空实例，版本从 0 开始。所有读取、绘制和关闭均在所属服务端线程执行。实例绑定世界，不能迁移到另一个 Level。
- `draw` 同步执行，完整声明下一幅画。缺失的键被移除，空块等价于 `clear()`。无重绘时一直保持上次结果。禁止在同一对象的绘制回调中重入绘制、清空或关闭。
- `displays` 是按声明顺序迭代的只读结构快照。结构不变时可复用同一 Map。旧 Map 的成员列表不会改变，但仍在用的 Display 对象会继续变化。删除成员后，持有旧 Map 的调用方也在延长旧对象与所属 Level 的生命周期。
- `structureVersion` 在成功提交的有序 `(key, Display 引用)` 序列变化时加一，每次绘制至多一次。内容、矩阵和插值变化不递增。顺序变化、新增、删除、类型更换和损坏对象替换都递增。只在同一 Drawing 内比较版本。
- `snapshot()` 返回最近一次成功绘制的不可变局部描述，包含内容和样式，不包含根矩阵、Display、玩家、世界或插值历史。旧 Picture 不跟随后续重绘。输入复制边界见第 4.4 节。内部可缓存到内容变化为止。`size` 按实际 Display 数量计算。
- `clear()` 保留所属世界，允许之后再画。`close()` 幂等，清空成员，释放模板、描述、缓存以及直接或经工厂闭包持有的 Level 引用，版本遵循相同规则。`level` 由可清空的内部引用提供，关闭后读取抛 `IllegalStateException`。关闭后只允许读取空成员表、版本和关闭状态，以及再次关闭。
- 调用方先解除外部绑定，再关闭 Drawing，并释放自己保存的旧 Map 和 Display。即使 Drawing 已关闭，这些借用对象仍可能持有旧世界。关闭不会替调用方摘除名牌或向世界发送移除请求。
- 线程错误、已关闭或重入抛 `IllegalStateException`。非法键、非有限数、无效参数抛 `IllegalArgumentException`。错误中包含图元路径或放置 ID。业务回调异常原样传播给独立调用者。

### 3.2 键、复用和删除

用户 ID 是非空白路径段，保留 `/` 用于层级、`#` 用于复合部件，禁止在段内出现。根文字 `"name"` 的公开键就是 `"name"`。`group("badge") { triangle("arrow", ...) }` 展开为 `badge/arrow#0` 至 `badge/arrow#2`。同级组名、图元名、嵌入 Picture 的前缀共用命名空间，重复声明直接失败。列表重排应使用业务稳定 ID。

| 前后两帧 | 对象处理 | 结构版本 |
|---|---|---|
| 同键同物理类型，属性变化 | 原地更新必要字段 | 不变 |
| 同键从文字变为矩形 | 都是 TextDisplay，重置全部不再适用的样式字段 | 不变 |
| 同键从文字变为物品 | 创建 ItemDisplay，旧对象退出活跃集合 | +1 |
| 只调整顺序 | 保留对象，发布新顺序 | +1 |
| 删除后下一次再加入同键 | 独立模式创建新对象，旧对象保持最后的内容 | 每次变化各 +1 |
| 应用失败后再次声明受损成员 | 即使同键同类型也替换受损模板，其余健康成员继续复用 | 恢复成功时 +1 |

独立模式不把已发布后删除的对象回收到其他键。外部绑定可能滞后一轮，立即复用会把新内容写入旧名牌。Scene 的私有对象可以使用有界池，条件见第 7 节。

### 3.3 写入时机与失败边界

先在临时收集器内执行 DSL、校验路径和数值、展开图元、准备所需新对象，再修改存量 Display。回调、校验或准备失败时，原有成员和属性保持不变。应用阶段只在 setter 成功后记录已应用状态，整个成功后才发布新成员表和版本。

**字段已写入时仍可能丢失通知。** Minecraft 26.4 的 `SynchedEntityData.set` 先写值，再调用 `onSyncedDataUpdated`，最后标脏。若其他 Mod 在 NameTagAPI 的尾部通知之前抛错，模板可能已经是新值，订阅者仍持有旧值。重试同值的普通 setter 可能跳过整个通知过程。

独立 Drawing 按以下规则恢复，Scene 的失败边界见第 7.4 节。

1. 应用中断时保留上次发布的成员表、结构版本和 Picture，丢弃未发布的新模板，向调用方传播异常。已借出的对象可能已部分更新，无法原子回滚。需要严格隐藏时由绑定方先摘除。
2. 标记写入或通知结果不确定的已发布模板。后续绘制必须先检查损坏标记，即使输入与旧缓存或当前字段相同。仍需显示的受损成员使用新模板完整写入，已省略的成员直接退出，其余成员按实际成功写入的状态做差量更新。
3. 恢复成功后按第 3.1 节发布结果。只有有序成员序列变化时才递增一次版本。失败重试期间保留损坏标记。外部适配器按第 5.2 节重新绑定，无需 Flux 调用 NameTagAPI 的刷新接口。

## 4. Canvas、图元和组合

### 4.1 公开 DSL

```kotlin
@FluxDsl
class FluxCanvas internal constructor(/* 收集器 */) {
    fun group(id: String, block: FluxCanvas.() -> Unit)
    fun transform(block: TransformScope.() -> Unit)
    fun font(font: FontDescription.Resource)
    fun font(font: FontDescription.Resource, block: FluxCanvas.() -> Unit)
    fun zStep(step: Float)
    fun draw(id: String, picture: FluxPicture, transform: TransformScope.() -> Unit = {})

    fun text(id: String, text: String, init: TextStyle.() -> Unit = {})
    fun textDisplay(id: String, text: Component, init: TextStyle.() -> Unit = {})
    fun itemDisplay(id: String, item: ItemStack, init: ItemStyle.() -> Unit = {})

    fun rect(id: String, width: Float, height: Float, color: FluxColor,
             init: RectStyle.() -> Unit = {})
    fun topLeftRect(id: String, x: Double, y: Double, width: Float, height: Float,
                    color: FluxColor, init: RectStyle.() -> Unit = {})
    fun itemPlane(id: String, width: Float, height: Float, color: FluxColor,
                  init: PlaneStyle.() -> Unit = {})
    fun triangle(id: String, p1: Vector3dc, p2: Vector3dc, p3: Vector3dc,
                 color: FluxColor, init: TriangleStyle.() -> Unit = {})
}

class TransformScope internal constructor(/* 当前矩阵 */) {
    fun translate(x: Float, y: Float, z: Float)
    fun translate(x: Double, y: Double, z: Double)
    fun rotateX(degrees: Float)
    fun rotateY(degrees: Float)
    fun rotateZ(degrees: Float)
    fun scale(x: Float, y: Float, z: Float)
    fun skew(angleX: Float, angleY: Float)
}
```

`FluxDsl` 为 Kotlin `@DslMarker`。Canvas、样式配置和变换作用域只在所属回调中有效，禁止保存后再次调用。复合图元使用 `fun FluxCanvas.xxx(...)` 扩展组合现有能力。首版实现 TextDisplay 和 ItemDisplay，BlockDisplay 作为后续物理类型扩展。

| 配置 | 首版字段和默认值 |
|---|---|
| 所有样式 | `billboard: Display.BillboardConstraints = FIXED`、`interpolationTicks: Int = 0`，时长非负 |
| TextStyle、ItemStyle、RectStyle、PlaneStyle | `x/y/z: Double = 0.0`。`topLeftRect` 的显式坐标加上样式偏移 |
| TextStyle | `scale: Float = 0.45f`、`font: FontDescription.Resource? = null`、`opacity: Int = 255`、`align: TextAlign = CENTER`、`background: FluxColor` 默认全透明、`seeThrough = false`、`shadow = false` |
| ItemStyle | `scale: Float = 1f`、`displayContext: ItemDisplayContext = FIXED` |
| RectStyle、TriangleStyle | `seeThrough = false`，颜色来自参数 |
| PlaneStyle | `opacity: Int = 255`，与颜色 alpha 相乘，沿用资源包色板及 15 级非零透明度 |
| 值类型 | `FluxColor(a: Int, r: Int, g: Int, b: Int)`、`toArgb(): Int`。通道和透明度范围 `0..255`。`TextAlign` 支持 LEFT、CENTER、RIGHT |

`text` 用纯文本，`textDisplay` 支持富文本。显式字体覆盖根样式字体，未指定时保留 Component 已设字体，再回退到作用域字体和默认字体。保留子组件自身的样式。原生物品没有通用透明度和穿墙字段。空物品允许占位。默认亮度初版延续现有文字与矩形全亮、物品平面 `(7, 7)`，普通物品使用原版环境亮度。

### 4.2 局部变换

- 坐标沿用 `+x` 向右、`+y` 向上、`+z` 朝观察者，长度以格为单位。文字和原生物品以中心定位，矩形与物品平面从左下角向右上延伸。`topLeftRect` 从左上角向右下延伸。
- 矩阵按 JOML 后乘顺序计算。`group` 继承父矩阵、字体和 z 步长，退出时在 `finally` 中恢复。`font(font) { ... }` 仅临时覆盖字体。`zStep` 默认 0，当前绘制有一个按声明顺序推进的深度游标。组本身不消耗步长，图元消耗一次，三角形的三片共享一次，额外保留片间微偏移。
- 嵌入 Picture 时以 `id` 添加路径前缀，外层深度偏移和附加变换作用于整体，消耗一次外层步长。Picture 内部的字体、颜色和深度已经确定。`draw(picture)` 直接替换整幅画时不增加前缀。
- 宽高必须为正且有限，零血量示例通过省略填充节点处理。点重合或共线的三角形在归一化前拒绝。矩阵、角度及几何中间结果必须有限。颜色转换、单位矩形校正、物品平面中心偏移、三角形分片都由绘制层完成。

```kotlin
val emblem = Flux.picture {
    rect("line", 1f, 0.1f, FluxColor(255, 220, 190, 60))
}
val panel = Flux.picture {
    draw("left", emblem) { translate(-2f, 0f, 0f) }
    draw("right", emblem) {
        translate(2f, 0f, 0f)
        rotateZ(180f)
    }
}
// panel 的两个键为 left/line 和 right/line
```

### 4.3 内部描述和属性写入

每个内部 `DisplaySpec` 对应一个物理 Display。矩形生成带空白文字和背景色的 TextSpec，三角形生成三份 TextSpec，物品平面生成 ItemSpec。`DisplaySpec`、实体工厂、矩阵缓存与 diff 结果均为内部实现，避免下游承担自定义规格的兼容责任。

```text
局部矩阵 = 组矩阵 × 节点矩阵 × 图元校正
最终矩阵 = 根矩阵 × 局部矩阵
```

局部计算和世界相对位移使用双精度，写入原版 Transformation 时才转成相应精度。绘制层分别比较材质、文字、通用样式和变换。只移动世界根矩阵时跳过文本构造和物品烘焙，但仍需处理所有受影响的最终矩阵。三角形相邻帧的旋转分解修正依赖历史，放在每个实际 Display 的写入器中。

首版通过普通 setter 替换变化后的值，禁止靠原地修改旧向量或栈并期待自动通知。比较物品需考虑数量和组件。仅发生目标变换变化时才发送插值启动信号，首次创建、换源、锚点跳变或目标大幅跳变直接定位。时长变化单独记录，静止帧不反复写 `transformationInterpolationDelay = 0`。

### 4.4 Picture 的输入复制边界

收集图元时捕获输入，保证调用方事后修改受支持的源对象不会改变旧 Picture、已发布模板或上次成功写入的比较基准。三者之间也要隔离可变值。不可变部分可以共享。

| 输入 | Flux 的责任 |
|---|---|
| JOML 向量、矩阵 | 按值复制，包括只读接口背后可能继续变化的对象 |
| 原版 Component | 递归隔离子组件、翻译参数中的组件、悬停文本等可变内容。仅调用 `Component.copy()` 仍可能共享子对象 |
| ItemStack | 隔离数量和组件增删、替换，处理受支持的嵌套可变值，如自定义名称中的文本。原版栈复制使用写时复制的组件映射，不能据此推断所有组件值均已深复制 |
| 第三方自定义组件 | 提供方须遵守组件值不可变约定，更新时替换整个值，禁止夹带世界或玩家引用。Flux 不递归复制任意第三方对象图 |

优先复用已冻结的描述，避免每 Tick 对所有物品做完整序列化往返。复制成本计入第 9.2 节的分配和耗时对照。

## 5. NameTagAPI 接入

依据 NameTagAPI `v2/26.4` 的 `326daa1`，核对了 `NameTags`、`DisplayGroup`、`DisplayTag`、`DisplayMixin`、`DisplaySource`、`NameTagSlot` 和 `DisplayGroupState`。该分支构建目标为 Minecraft **26.4.1**，Flux 基线为 **26.4**。下面给出适配器设计，联调前需要对齐游戏、映射和依赖版本。没有假设 NameTagAPI 需要新增接口。

### 5.1 默认走固定组

同一宿主的所有可见玩家使用同一套模板时，固定组可以共享成员和订阅。`DisplayGroup` 会复制成员列表，模板对象仍然是原引用。`NameTags.attach(host, id, List<Display>)` 按模板 UUID 生成键，此处使用 builder 保留 Flux 的成员键。

以下类属于下游，完整演示第 1 节血条的创建、更新和释放。约定一个绑定独占一个 `(host, id)`，所有重绘都经过它。示例可见性仅演示隐身检查，队伍与权限由业务补充。

```kotlin
class HealthTag(
    private val host: ServerPlayer,
    private val id: Identifier
) : AutoCloseable {
    private val bar = FluxDrawing(host.level())
    private var boundVersion = -1L
    private var closed = false

    fun update(name: String, hp: Float, shield: Boolean) {
        check(!closed && host.level() === bar.level && !host.isRemoved)
        bar.draw { healthBar(name, hp, shield) }
        if (boundVersion == bar.structureVersion) return

        val group = DisplayGroup.builder()
            .height(0.52)
            .visibleWhen { entity, viewer -> !entity.isInvisibleTo(viewer) }
        for ((key, template) in bar.displays) {
            group.part(key, template)
        }
        NameTags.attach(host, id, group.build())
        boundVersion = bar.structureVersion
    }

    override fun close() {
        if (closed) return
        NameTags.detach(host, id)
        closed = true
        bar.close()
    }
}

// 在玩家已入世时创建，保存到当前玩家会话
val tag = HealthTag(player, Identifier.fromNamespaceAndPath("example", "health"))
tag.update("Alex", 1f, false)      // 首次挂载
tag.update("Alex", 0.65f, false)   // 原对象写入，成员表不变
tag.update("Alex", 0.65f, true)    // 新增 shield，同槽替换固定组
// 业务结束，在宿主仍有效时
tag.close()
```

`boundVersion` 表示已提交的挂载请求，不代表客户端已收到。空组不占高度。同槽替换时保留原布局配置，持续可见且键和实体类型匹配的成员可沿用虚拟身份。插值连续性还要求模板对象未更换。避免每次重绘都先 `detach` 再 `attach`，否则会建立新槽。

### 5.2 哪些改动需要通知

| 业务变化 | Flux 处理 | NameTagAPI 处理 |
|---|---|---|
| 血条从 100% 到 65% | 更新原有填充模板的目标变换，按需启动插值 | 普通 setter 自动通知活跃订阅，保持挂载 |
| 血量到零、护盾出现、成员重排、模板被替换（含第 3.3 节的失败恢复） | 发布新成员快照，结构版本递增 | 固定组以原槽 ID 重新构建并挂载，重新订阅替代模板 |
| 可见性依赖观看者 | 模板可共享 | 用 `visibleWhen` 逐轮判断，避免按观众重绘 |
| 观察者需要不同组合 | 预先准备共享或各自的模板与成员列表 | 用 `DisplayTag.parts` 选取列表，必要时 `invalidateTag(host, id)` |
| 布局高度、优先级或绑定规则改变 | 绘制结构可能完全不变 | 适配器单独更新配置，固定组重新挂载 |

`invalidateTag` 对固定组无效。`invalidateTemplate` 面向外部原地改写可变内容的情形，Flux 的正常 setter 路径不依赖它。NameTagAPI 在发包时叠加槽的抬升量，Flux 保留局部位移，避免重复抬升。

### 5.3 按观察者选择组合

```kotlin
class AudienceTag : DisplayTag {
    var full: List<DisplayPart> = emptyList()
        private set
    var compact: List<DisplayPart> = emptyList()
        private set

    fun replaceMembers(bar: FluxDrawing) {
        full = bar.displays.map { (key, display) -> DisplayPart(key, display) }
        compact = full.filter { it.key() == "name" }
    }

    override fun isVisible(host: Entity, viewer: ServerPlayer) =
        !host.isInvisibleTo(viewer)

    override fun parts(host: Entity, viewer: ServerPlayer) =
        if (viewer.isSpectator) compact else full

    override fun updateIntervalTicks(viewer: ServerPlayer) = 0
    override fun lineHeight(viewer: ServerPlayer) = 0.52
}
```

首次重绘后调用 `replaceMembers` 并挂载一次。以后结构变化时先替换列表，再 `NameTags.invalidateTag(host, id)`。示例间隔 0，因此玩家切换旁观状态时也需要主动刷新。若无可靠事件则改为正间隔。返回的列表在读取期间保持稳定。不要在逐观察者 `parts` 里反复重绘同一个模板，统一采集时所有人都会读到最后一次写入。敌我颜色不同可以维护两套 Drawing，相同的静态装饰共享 Picture。

### 5.4 结算和解绑

在服务端线程、NameTagAPI 本轮采集前完成业务更新。框架先求值再集中采集，采集后更新留到下轮。结算期间的挂载、摘除和按槽刷新可能排队。避免靠两个 Mod 的 `END_SERVER_TICK` 注册顺序保证同帧可见，也不要把 Scene 的延迟绘制回调用作名牌更新入口。

第 5.1 节的 `close()` 只适用于独占槽且宿主、世界均未更换的情况。宿主替换、跨维度或临时世界关闭前，优先由下游解除绑定。若定义已被 NameTagAPI 迁移，应在**当前有效宿主**上以原 ID 替换或摘除，再释放旧 Drawing。

支持同槽交接的适配器由下游会话管理器记录当前绑定实例。交接时先更新槽归属，旧绑定延迟关闭时核对所有权，只有当前持有者可以执行 `detach`。已交接的旧绑定只释放自己的资源。每个 Mod 使用自己的 ID 命名空间，Flux 不持有全局玩家表。

## 6. Scene 公开 API

### 6.1 放置和撤下

```kotlin
class FluxScene(val sceneId: String) : AutoCloseable {
    val isClosed: Boolean

    fun place(id: String, viewers: Collection<ServerPlayer>, position: Vec3,
              orientation: FluxOrientation = FluxOrientation.WORLD,
              content: FluxCanvas.() -> Unit)
    fun place(id: String, viewers: Collection<ServerPlayer>, position: Vec3,
              picture: FluxPicture, orientation: FluxOrientation = FluxOrientation.WORLD)

    fun place(id: String, viewer: ServerPlayer, position: Vec3,
              orientation: FluxOrientation = FluxOrientation.WORLD,
              content: FluxCanvas.() -> Unit)
    fun place(id: String, viewer: ServerPlayer, position: Vec3,
              picture: FluxPicture, orientation: FluxOrientation = FluxOrientation.WORLD)

    fun remove(id: String)
    fun remove(id: String, viewer: ServerPlayer)
    fun removeViewer(viewer: ServerPlayer)
    fun clear()
    override fun close()
}

class FluxOrientation private constructor(/* 方向快照 */) {
    companion object {
        val WORLD: FluxOrientation
        fun facing(up: Vector3dc, normal: Vector3dc): FluxOrientation
        fun of(matrix: Matrix4dc): FluxOrientation
    }
}
```

`WORLD` 沿用当前 `STANDARD_ORIENTATION` 的数值行为，移除公共可变矩阵常量。`facing` 取屏幕上方向和指向观察者的法线，拒绝零向量、共线和非有限输入。`of` 复制已有方向矩阵，要求有限、无平移和透视。`position` 指定放置的世界原点，画面相对原点的偏移使用局部 `transform`。含平移的旧矩阵按第 8.1 节迁移。

`billboard` 由客户端按视角旋转节点及其局部偏移。Scene 自动选择锚点策略，保证放置的世界原点不随观察者转动。调用者无需设置 `forceReanchor`，具体规则见第 7.2 节。

```kotlin
// 同一玩家的两个个人放置，互相不会覆盖
val look = player.lookAngle
val center = player.eyePosition.add(look.scale(3.0))
val up = if (kotlin.math.abs(look.y) > 0.999)
    Vector3d(0.0, 0.0, 1.0) else Vector3d(0.0, 1.0, 0.0)
val facing = FluxOrientation.facing(up, Vector3d(-look.x, -look.y, -look.z))
scene.place("hud", player, center, facing) {
    text("score", score.toString())
}
scene.place("hint", player, center.add(0.0, 0.4, 0.0), hintPicture, facing)
```

### 6.2 身份和每轮规则

- 可提前构造，首次有效放置时注册，`sceneId` 仅用于诊断。放置与结算在服务端线程执行。共享键为 `Shared(id)`，个人键为 `Personal(uuid, id)`。同名个人、共享放置可同时存在，同一玩家能看多个组。`id` 非空白。
- `place` 当场保存位置、方向、内容来源和观众快照。共享世界从非空观众推断，调用时混用世界直接拒绝且不覆盖已有声明。个人使用当前玩家的世界。跨轮世界改变则销毁旧世界实例，重新创建。
- 观众快照记录 UUID、声明时的连接实例及 Level。同一 UUID 只保留当前有效会话，重复观众去重。提交前核对在线玩家、连接及实际 Level，禁止仅按 UUID 查回新玩家替换旧声明。重连后必须收到针对新会话的显式声明。
- `place { ... }` 声明时不执行内容块。结算时只执行最后一个仍有效、非空观众放置的回调。闭包读取的是执行时的变量，需声明时冻结内容可先构建 Picture。`place(..., picture)` 直接使用所传快照。当轮最后一次调用可切换这两种输入，放置身份不变。
- `remove(id)` 撤下共享放置，`remove(id, viewer)` 撤下指定会话的个人放置。`removeViewer` 撤下该会话所有个人放置，并从本轮已声明的共享组移除。`clear` 撤下全部。它们只作用于当前已有声明，后续显式 `place` 可重新加入。
- 显式空集合撤销本轮同键共享声明。非空集合过滤后全失效则忽略该次调用，保留本轮已有声明。结算时无有效观众、未续报或已撤下都释放整个放置和空闲池。**内容为空且仍有观众**表示活跃放置本轮没有图元，允许暂存已清空的池内实体。两个行为须分别测试。
- `close` 幂等，立即停止接收声明，撤销授权、注销并排队清理，之后新声明抛 `IllegalStateException`。
- 断线时立即撤销对应连接对个人、共享及空闲实体的追踪授权，使该会话的待处理声明失效。实体移除可延迟至安全提交点。处理旧连接迟到的断线事件或 `removeViewer` 时必须匹配连接实例，不能撤销同 UUID 新会话的声明或授权。
- 以注册表开始结算为分界。之前的声明当轮处理，之后到达的普通场景声明进入下一轮。每轮交换收集表与处理表，禁止遍历时修改正在处理的集合。关闭或世界失效使未提交工作失效，回调内关闭也不能在随后复活实体。服务端停止时丢弃未执行内容，清空实体与队列。

### 6.3 三种负载该如何写

| 场景 | 使用方式 | 共享的工作 |
|---|---|---|
| 静态公告板 | 构建一次 Picture，每 Tick 续报同一个共享放置 | 几何和世界实体都可复用 |
| 各玩家同款 HUD | 同一 Picture，多次个人放置 | 几何相同，位置、追踪和插值历史独立 |
| 独立名牌和世界预览 | `bar.draw { ... }` 后挂原模板，`scene.place("preview", players, center, bar.snapshot())` 每轮取最新快照 | 复用局部描述，世界实体不影响名牌 |

## 7. 运行时、原版追踪和异常

### 7.1 一份绘制实现，两种驱动方式

```text
drawing
  CanvasCollector  收集和校验局部图元，按键生成有序的 DisplaySpec
  DrawingRuntime   比较旧状态，产生保留、写入、新增、退出成员
  DisplayWriter    写入普通 setter，保存成功状态和插值历史
  FluxDrawing      以单位根矩阵同步驱动运行时，向外发布模板
scene
  FluxScene        收集每轮声明
  PlacementRuntime 每个放置持有一个 DrawingRuntime、锚点和观众集合
  WorldDisplayPool 提供受限实体，负责入世、隐藏、回收和移除
  Tracking         将成员变化交给原版追踪器
  SceneRegistry    调度、隔离失败、关闭时清理
```

以上为内部职责划分，可以合并实现。绘制运行时接受内部实体创建函数和根矩阵，不需要识别场景或玩家。独立模式直接创建未入世对象。世界模式由 Scene 提供受限实体或独占池中可用的旧对象，退出成员交还 Scene。用同一套属性写入代码，避免两种模式分别维护文字、材质和三角形算法。

### 7.2 Tick 末提交

1. 冻结声明，排除断线、失效世界及已关闭实例。处理遗漏或撤下。为最终有效声明准备局部描述，校验并计算下一组成员。
2. 按会话比较新旧名单，同 UUID 换连接也算旧会话离开、新会话加入。先撤销离开者的授权，通知原版追踪器解除其追踪。更新期间旧实体只允许保留成员追踪。不要让离开者收到新一轮敏感内容。
3. 根据本轮活跃图元选择锚点，计算 `root = T(position − anchor) × orientation`。移动锚点时同步移动存量和池中实体。锚点策略切换造成的跳变需重置受影响的插值历史。
4. 执行绘制 diff，先清空或撤下退出节点，再写保留及新增对象。新对象写完属性和位置后暂不入世。从池中取出的对象已经入世，按存量实体处理。
5. 有新增观众时，在开放名单前刷新脏的存量实体配对缓存，包含仍可追踪的空闲实体。再次排除回调期间失效的会话。若世界或放置失效，或名单已空，取消入世并清理。否则按最终名单更新放置内共用的授权表，对受影响的存量实体调用原版 `updatePlayer`。最后对新对象执行 `addFreshEntity`，由原版按最终名单完成首次配对。
6. 只在相关实体操作成功后提交缓存和实际成员状态。清除声明闭包和临时引用。清理请求在结算前后都要排空，避免关闭后残留待生成命令。

#### 锚点与 Billboard

Minecraft 26.4 的 `DisplayRenderer.submit` 先应用 Billboard 旋转，再乘 Display 的 Transformation。若把世界位移 `position − anchor` 放进动态 Billboard 的变换，画面原点会变成 `anchor + R(viewer) × (position − anchor)`。两个观察者可能看到不同的中心。

| 本轮活跃内容 | 整个放置的锚点策略 |
|---|---|
| 首次创建 | `anchor = position` |
| 全部为 `FIXED` | 保留锚点，漂移超过 104 格时移到 `position`，其余位移由根矩阵承担 |
| 至少一个非 `FIXED` 节点，包括混合画面 | 每轮令 `anchor = position`，通过实体位置跟随移动，根矩阵只保留方向。首次切入时立即消除累计偏移 |
| 空内容且仍有观众 | 可保留空闲池，再次出现内容时先重新选择策略再复用 |

连续跟随时局部动画仍按节点设置插值。首版不拆分同一放置的锚点，单独统计动态 Billboard 带来的实体移动开销。原版依实体所在区块和位置追踪，大跨度画面需在不同位置分别放置。独立 Drawing 不使用场景锚点，名牌的世界位置由宿主系统负责。

#### 原版追踪入口

原版在玩家入世等时机也会调用 `TrackedEntity.updatePlayer`，可能早于 Flux 下一次结算。个人、共享和空闲实体均使用所属放置的实时授权表。每次原版询问可见性时，都要验证连接身份和实际世界，保留原版附加条件。示意如下。

```kotlin
override fun broadcastToPlayer(player: ServerPlayer): Boolean =
    player.level() === level() &&
        player.connection != null &&
        allowed[player.uuid] === player.connection &&
        super.broadcastToPlayer(player)

override fun shouldBeSaved(): Boolean = false
```

授权表随放置清理，不能在断线后长期持有连接。追踪距离和区块条件仍由原版判断。只在场景内部访问 `ChunkMap.entityMap`、`TrackedEntity.serverEntity` 和 `sendDirtyEntityData` 等版本敏感接口。无需为所有玩家每轮手动发送实体包。

### 7.3 更新与回收

| 变化 | 必做工作 | 可以跳过 |
|---|---|---|
| 同一 Picture、位置、根和会话名单均不变 | 核对世界、实体存活和待修复标记 | 高级绘制、正常属性重写 |
| 只换观众 | 比较名单，刷新受影响的追踪关系 | 对相同 Picture 重新构建几何 |
| 只移动位置或方向 | 按锚点策略更新实体位置，根变化时组合受影响的最终矩阵 | 重建文本、颜色和物品模型 |
| 局部参数变化 | 按稳定键比较并写变化字段 | 重建未变化的实体 |
| 实体被外部丢弃或卸载 | 移除旧引用并在世界可用时重建，重新配对 | 重画缓存 Picture |
| 锚点区块不可用 | 撤下旧实体，放置保持待恢复状态，待区块可用且续报时恢复 | 反复尝试生成或强制加载区块 |

独立模式没有跨键池。世界模式先沿用当前每个放置每类最多 128 个空闲对象的上限，作为可调实现参数。回收时立即隐藏、清空文本或物品及敏感字段，清除变换历史。复用时完整重置，避免继承旧的背景、flags、插值和亮度。空闲对象仍可能被追踪，统计时必须与活跃实体分开。不得跨世界或跨放置借用实体。

### 7.4 故障处理

- **声明失败**　单个放置的绘制回调抛错或参数校验失败时，本轮撤下该放置并记录场景、放置及图元键。不能因保留旧画面而继续向退出者展示。其他放置继续。下一轮有效声明可以重建。
- **应用失败**　`addFreshEntity` 返回 false、字段应用或追踪刷新抛错时，撤销该放置的全部授权，撤下存量、空闲和部分入世的对象，取消未完成操作。下一轮有效声明重建，不复用同步状态不确定的实体。清理失败保留待处理引用并记录错误。不能保证已发出的客户端更新可撤销。
- **世界切换和关闭**　以实际 Level 实例区分世界，卸载时释放相应放置和池，停止后不保留服务器引用。独立 Drawing 由创建者关闭。区块卸载恢复及世界卸载事件顺序是需要验证的场景，不视为现有分支已保证。
- **可观测性**　对重复错误按场景和放置限频。测试工具记录绘制次数、节点和模板数量、属性写入、创建与回收、成员变化和配对次数。首版不把这些计数器固化成公开 API。

## 8. 从 shared-groups 迁移

按允许源码与二进制破坏性更新设计 v2。下游重新编译并限制兼容主版本。发布时同步更新文档、示例和依赖元数据。保留 1.x 分支作为回退路径，暂不引入两套运行时或自动转换旧画面的兼容层。

| 当前调用或类型 | v2 对应 | 迁移注意 |
|---|---|---|
| `scene.view(player, pos, orientation) { ... }` | `scene.place("main", player, pos, FluxOrientation.of(orientation)) { ... }` | 用固定个人 ID 延续每位玩家一个画布的语义。仅无平移、无透视的矩阵可直接转换 |
| `scene.viewGroup(key, viewers, pos, orientation) { ... }` | `scene.place(key, viewers, pos, FluxOrientation.of(orientation)) { ... }` | 矩阵限制同上。保留同键最后声明生效、空组释放和重叠分组 |
| `scene.removeViewer(player)`、`scene.destroy()` | `scene.removeViewer(player)`、`scene.close()` | 关闭后继续声明会报错 |
| `scene.FluxCanvas`、`scene.FluxColor` | `drawing.FluxCanvas`、`drawing.FluxColor` | 改 import，ARGB 顺序不变 |
| `FluxCanvas.STANDARD_ORIENTATION`、`screenOrientation` | `FluxOrientation.WORLD`、`FluxOrientation.facing` | 默认世界朝向可省略 |
| `FluxNode.Align`、各类节点配置 | `TextAlign` 和样式类 | 旧状态对象和后端类不成为新公共 API |
| `itemDisplay(id, width, height, color)` | `itemPlane(id, width, height, color)` | 沿用资源包平面。新 `itemDisplay` 接收 ItemStack |
| `group`、`font`、`zStep`、`triangle` | 同名 DSL | 检查路径保留字符、重复键、退化图元及深度规则变化 |
| `topLeftRect` | 同名 DSL | 明确显式坐标与样式偏移相加，审查旧代码是否同时设置了两者 |
| `FluxGrid.draw`、`FluxFade` | 保留工具入口并更新 Canvas 引用 | 距离淡出依赖观众位置，不能把不同淡出结果强行共享 |
| `FluxGui`、`CinematicCamera` | 保持现有 [GUI 与运镜 API](api.md) | 不改变 Tick、菜单点击、相机恢复和销毁约定 |

### 8.1 旧矩阵含平移时怎样迁移

先辨认平移的用途。若它表示整个放置在世界中的移动，更新 `position`。若业务需要让实体留在观察者附近，并将图形显示在远处，应保留原来的追踪位置，把偏移及后续旋转放入同一个局部变换，维持原矩阵乘法顺序。

HGWar 1.21.11 的内嵌 Flux 在 `WaypointRenderer.draw` 中使用后一种方式。远处路标为 `FIXED`，矩阵为 `T(offset) × Ry × Rx`。以下为迁移伪代码，角度由业务提供。

```kotlin
// 旧用法，偏移和旋转都在 orientation 内，JOML 使用弧度
val matrix = Matrix4d()
    .translate(offset.x, offset.y, offset.z)
    .rotateY(Math.toRadians(yawDegrees.toDouble()))
    .rotateX(Math.toRadians(pitchDegrees.toDouble()))
scene.view(player, nearPlayer, matrix) { drawMarker() }

// v2，保留靠近玩家的放置位置，DSL 使用度数
scene.place("marker", player, nearPlayer) {
    transform {
        translate(offset.x, offset.y, offset.z)  // Double
        rotateY(yawDegrees)
        rotateX(pitchDegrees)
    }
    drawMarker()
}
```

近处路标改用 `CENTER` 时直接传目标位置并去掉这段远距偏移，交由第 7.2 节的跟随策略处理。HGWar 提供的是业务用例，迁移示例未在两个游戏版本间联调。

### 8.2 代码迁移落点

| 当前源码 | 拆分方向 |
|---|---|
| [FluxCanvas](../src/main/kotlin/top/mythcraft/flux/scene/FluxCanvas.kt) 与 [FluxNode](../src/main/kotlin/top/mythcraft/flux/scene/FluxNode.kt) | 从单位矩阵开始，保留 DSL，配置与内部物理描述分开 |
| [FluxDisplayPool](../src/main/kotlin/top/mythcraft/flux/scene/backend/FluxDisplayPool.kt) | `applyTriangle` 等局部几何迁入 drawing，setter 与插值归绘制写入器。观众、入世和世界池留在 scene |
| [FluxPlaneMaterial](../src/main/kotlin/top/mythcraft/flux/scene/backend/FluxPlaneMaterial.kt) | 单位图形和色板归 drawing。缓存值与写进实体的可变物品栈分离 |
| [FluxScene](../src/main/kotlin/top/mythcraft/flux/scene/FluxScene.kt) | 合并个人和分组运行时，保留不同键空间，拆出根矩阵和声明收集 |
| [FluxDisplays](../src/main/kotlin/top/mythcraft/flux/scene/backend/FluxDisplays.kt) 与 [访问加宽配置](../src/main/resources/flux.accesswidener) | 保留受限世界实体与配对访问，独立模板不依赖这些追踪入口 |
| [FluxSceneRegistry](../src/main/kotlin/top/mythcraft/flux/scene/backend/FluxSceneRegistry.kt) 与 [FluxCommandBuffer](../src/main/kotlin/top/mythcraft/flux/scene/backend/FluxCommandBuffer.kt) | 保留统一提交点，以放置为失败边界，取消失效任务，成功后记账 |

### 8.3 发布与依赖约束

审查时 Flux 标签 `1.1.2` 构建目标为 Minecraft 26.2，[README](../README.md) 写为 26.3，`2acd240` 的[构建配置](../gradle/libs.versions.toml)为 26.4。第 5 节指定的 NameTagAPI 提交面向 26.4.1，元数据限定独立服务端。联调前选定共同的游戏与依赖版本，按实际构建和验证结果同步 README、示例和 Fabric 元数据，不从版本号相近推断兼容性。

- 下游在 `fabric.mod.json` 中声明兼容的 Flux 主版本范围，例如 2.x 使用 `">=2.0.0 <3.0.0"`。仍维护的 1.x 下游应按实际最低版本声明依赖并加上 `<2.0.0` 上限。独立安装和通过 `include` 嵌入都要声明约束。
- 旧 README 示例允许 `"flux": "*"`。已经发布的宽松依赖无法由新版 Flux 自动修正。迁移指南应列明此风险，要求核对整合包中的旧调用方，并提供返回完整 1.x 组合的路径。
- 同一整合包内的下游必须存在共同可用的 Flux 版本。用两个独立 Mod 做安装测试，验证互斥的主版本约束能在加载阶段暴露，避免把缺失类或方法留到业务首次调用时才发现。

### 8.4 实施顺序

1. **独立绘制先跑通**　提取局部图元和物理属性写入器，完成 `FluxDrawing`、Picture 和无场景测试。保留原场景入口作为行为对照。在对齐版本的独立集成测试中完成名牌挂载、属性变化和结构变化。
2. **让 Scene 使用同一份绘制实现**　换成每个放置一个运行时，移植原版追踪和入世池。先平移现有 GameTest 的断言，再加故障、换组和恢复场景。迁移 `FluxGrid` 及示例。
3. **验证后收敛 API**　比较相同负载，确认没有第二套绘制路径。完成客户端验证、迁移指南及发布依赖检查后，再移除旧入口。若新路径不达标，回退完整的 1.x 依赖组合，不混用跨主版本后端。

## 9. 验收与性能验证

### 9.1 正确性验收

| 编号 | 输入与操作 | 可观察结果 |
|---|---|---|
| D1 | 不初始化 Scene，绘制 `1.0 → 0.65 → 0.65` 血条 | 无新增世界实体。三次成员引用一致，第二次只写填充变化，第三次无属性写入 |
| D2 | 血量归零、恢复、新增护盾、重排、同键换类型 | 版本每次结构变化只增一，旧 Map 结构保持，旧对象不串用 |
| D3 | 嵌套 Picture 后修改源矩阵、子文本、翻译参数、悬停文本、物品数量及自定义名称 | 旧 Picture 再绘仍为原值，既有模板不变，随后提交修改过的输入能识别变化。三角形恰有三个物理键，相同前缀冲突明确失败 |
| D4 | 回调中断、重入、重复键、非法几何。另在 setter 已写值但尚未通知时注入异常，再重试相同输入 | 准备失败不碰旧画面。应用失败不发布新表、版本或 Picture。恢复后只替换受损模板，版本只增一次，再画同值不重写 |
| D5 | 保留已关闭的 Drawing，释放绑定和借用引用，重复关闭并读取 `level` | 成员为空，重复关闭不再递增版本，读取世界抛错。检查引用链，Drawing 不再经字段、缓存或闭包持有旧 Level |
| N1 | 挂载固定组后只改变血量，再增删护盾 | 属性变化不重新挂载。结构变化同槽替换，持续成员保持预期虚拟身份，无多余入世实体 |
| N2 | 两位观察者选择不同组合，再切旁观、解绑、重生或换维度 | 选择刷新正确，没有串色、旧绑定误摘或旧世界模板残留 |
| N3 | 固定组活跃订阅时，在字段写入后、NameTagAPI 收到通知前抛错，重试相同输入，再修改一次 | 同槽重新绑定替代模板，观察者收到修复后的元数据和后续增量。检查发包内容，不能只读回服务端字段 |
| N4 | 同槽交接后旧绑定迟到关闭，另一个 Mod 持有不同命名空间的槽 | 新绑定和另一 Mod 的槽仍生效，旧绑定释放自身资源 |
| S1 | 迁移 [SceneGameTest](../src/test/kotlin/top/mythcraft/flux/scene/SceneGameTest.kt) 的 `sharedVisibility`、`overlappingGroups`、`personalVisibility` | 维持去重、隔离、清空后复用、同 Tick 配对数据、个人和多组共存、不存盘及销毁断言 |
| S2 | 同轮 `A,B → B,C`，内容 `old → new`，同时改变节点 | A 不接收新内容。B 正常更新。C 首次配对只含新内容，下一次原版同步前检查包 |
| S3 | 同一全 `FIXED` Picture 放两处同时用作名牌，移动一处跨越 104 格阈值 | 两组世界实体独立，名牌局部变换不变，另一处无多余写入 |
| S4 | 跨世界、区块卸载重载、手动移除实体 | 旧世界授权失效，持续声明可恢复，不重复生成，不强加载区块 |
| S5 | 分别注入单个放置回调失败、setter 中断、入世返回 false，另测回调内关闭 Scene、停服再启动 | 单个放置失败不影响同级放置，续报时重建且不复用受损实体。关闭后无对象复活，注册表不持有上一服务器 |
| S6 | 两个不同视角的客户端观看同一面板，先移动 20 格，再从全 `FIXED` 切到含 `CENTER` 的混合画面，继续移动并转动视角 | 切换当轮消除累计偏移，两端看到的放置原点均跟随目标，局部朝向按节点变化。检查连续移动下的插值和抖动 |
| S7 | 旧连接断开后、下一次结算前，让同 UUID 新连接触发原版配对。新会话显式加入后再投递旧断线事件 | 重新声明前，个人、共享及空闲实体均不向新连接配对。重新声明后只收到当前内容，迟到事件不误撤新授权 |
| S8 | 按第 8.1 节迁移含平移的远距路标，再切换为近距 Billboard | 远距实体留在可追踪位置，局部偏移和旋转顺序保持，近距原点不随视角漂移 |
| M1 | 两个下游分别嵌入 1.x 和 2.x 并声明互斥范围，再用共同兼容的 2.x 组合对照 | 前者在加载时报告版本冲突，后者可启动并分别执行两个下游的实际调用 |

真实客户端单独检查三角形拼缝与插值、名牌高度和 Billboard、移动时抖动、同 Tick 换组闪现、物品平面资源包、区块往返与重连。服务端实体数量和包断言不能代替这些检查。

### 9.2 对照负载

用 `2acd240` 作世界场景基线，保持 Minecraft、JDK、资源包、玩家数量、可追踪范围、每帧内容和变化序列一致。固定预热与采样窗口，多轮交错运行。接入 NameTagAPI 时另设相同版本的手写原版模板对照，区分模板更新成本与名牌同步成本。

| 负载 | 比较重点 |
|---|---|
| 32 人看同一静态面板，随后轮换成员 | 每轮 DSL 执行次数、追踪刷新、首发和增量包 |
| 32 份个人动画，另测 32 份同图不同位置 | 高变化输入下的回归风险，以及复用局部描述能省去的计算 |
| 16v16，每目标 12 个固定成员，血量稀疏更新，位置持续变化 | 分别测试全 `FIXED` 和动态 Billboard，记录实体位置更新、最终矩阵、追踪变化、移动包和元数据包 |
| 名牌仅改血量、频繁增删护盾、切换敌我组合 | 结构重绑频率、模板分配、订阅、成员选择及包量 |
| 大量节点撤下再恢复、长时间空内容和销毁 | 活跃与空闲数量、分配、存活引用及回收延迟 |

假定 32 名玩家仅看其余 31 人，每条血条的 12 个成员均可见。逐观察者独立创建时理论上需要 `32 × 31 × 12 = 11,904` 个世界 Display。每目标共享一组时有 `32 × 12 = 384` 个活跃世界 Display，独立名牌方案则有 384 个未入世模板。三种情况都可能有 11,904 对观察者与可见成员关系。另计空闲池、辅助实体、虚拟身份和实际包量，不能按对象数量比例推断网络收益。

额外记录以下三组指标。

- **临时分配**　分开记录 DSL 样式、DisplaySpec、路径字符串、矩阵与向量、文本和物品快照的分配。对照每轮执行 DSL 与复用同一 Picture，关注逐人动画的成本。
- **稳定结构**　固定 12 个成员，预热后仅修改血量，保持绑定和可见性稳定。分别统计 setter 次数、元数据包、模板创建、结构版本递增和重新挂载。正常更新期间后三项应为零。
- **池的长期持有**　记录每类实体的命中率、空闲时间、持续追踪数量和释放延迟。32 个放置若都曾填满两类池，理论容量上界为 `32 × 2 × 128 = 8,192` 个空闲实体。固定 12 成员的常规负载不能代表这个峰值。另设突增后长时间空内容的对照，再决定是否需要超时淘汰或全局预算。

报告每 Tick 绘制与场景提交耗时、整 Tick p50/p95/p99、分配量、活跃和空闲对象、追踪变化与包字节数。未完成对照前不承诺提速。若静态画面更快而逐人动画退化，应分别报告并定位到几何、属性写入或追踪阶段。

## 10. 待确认的公共契约

以下三项会改变下游代码形态，建议先定下它们，再细化内部类名。当前均为提案。

- [ ] 接受独立 Drawing 同步、全量声明、稳定键原地更新，外部只读借用模板。
- [ ] 接受 Scene 直接接收 DSL 或 Picture，跨用途通过显式 `snapshot()` 共享局部描述，隔离世界实体。
- [ ] 接受首版通过结构版本驱动下游绑定，固定组优先，暂不提供 Flux 核心对 NameTagAPI 的硬依赖。
