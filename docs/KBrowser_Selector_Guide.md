# KBrowser 选择器使用指南

> [← 返回 API 参考](KBrowser_API_Reference.md)

---

## 概述

KBrowser 的 AXTree 快照为每个 DOM 节点动态生成唯一的 CSS 选择器（`AxNode.selector` 字段）。该选择器与当前快照的 DOM 状态绑定，每次快照（`snapshot()`）重新生成，不会过期。

核心价值：
- **抗 anti-bot 混淆**：不依赖 class 名，站点改 class 名无效
- **保证唯一**：每个节点的 selector 只匹配自己，不会选错
- **即用即抛**：快照时生成，操作时使用，不需要硬编码

---

## 选择器生成策略

按优先级从高到低：

| 优先级 | 策略 | 示例 | 说明 |
|--------|------|------|------|
| 1 | `#id` | `#login-btn` | id 存在且在文档中唯一时使用，最短最稳定 |
| 2 | 稳定属性 | `input[name="query"]` | data-testid / data-id / data-key / name / aria-label，唯一时使用 |
| 3 | 结构路径 | `body > div > ul > li:nth-of-type(3) > a` | 兜底方案，100% 唯一，完全不依赖 class 名 |

只有当高优先级策略验证唯一性失败时，才会降级到下一级。

---

## 遮挡检测（occludedBy）

桌面快照可以为可交互节点输出中心点的遮挡信息。比如下面的按钮中心点被另一个 DOM 节点挡住。

```yaml
- role: "button"
  refid: "r42"
  text: "登录"
  occludedBy: "backend:314"
```

遮挡标记可以是 ref，也可以是 `backend:<id>`。挡住按钮的容器未必在 YAML 里带 ref。处理时先找浮窗里的「关闭」或「取消」，再取快照。ref 点击在鼠标按下前重新检查命中点，发现遮挡时返回 `OperationResult.Failure`。页面布局可能变化，即使快照里没有遮挡字段，点击前也会按实时位置检查。

---

## 使用方式

### 1. 从 AXTree 获取选择器

```kotlin
val tree = page.snapshot().rawTree.getCleanedAxTree()

// 每个节点都有 selector 字段
tree.nodes.forEach { node ->
    println("${node.role}: ${node.text} → ${node.selector}")
}
```

AXTree JSON 输出示例：
```json
{
  "refid": "r42",
  "role": "textbox",
  "text": "",
  "selector": "input[name=\"query\"]",
  "centerX": 640,
  "centerY": 160
}
```

### 2. 用选择器操作元素

```kotlin
// 从 AXTree 找到目标节点
val searchBox = tree.nodes.first { it.role == "textbox" && it.text.isEmpty() }

// 用它的 selector 进行坐标模式操作（物理事件）
page.locator(searchBox.selector).click()
page.locator(searchBox.selector).type("逐字符输入")

// 或者直接进行 JS 模式操作（直接 DOM 事件模拟，无视遮挡）
page.locator(searchBox.selector).jsClick()
page.locator(searchBox.selector).jsFill("搜索内容")
```

### 3. 在测试面板中使用

1. 点击 **Aria** 按钮获取 AXTree
2. 在 Aria Tab 中找到目标节点的 `selector` 字段值
3. 复制该值（注意：JSON 中的 `\"` 实际是普通引号 `"`，粘贴时去掉反斜杠）
4. 在 KBLocator 区域：选择器类型选 **CSS**，粘贴选择器
5. 填入测试值，点击对应操作按钮（如 Click、JS Click、JS Fill 等）

---

## 关于 JSON 转义

AXTree 以 JSON 格式输出，JSON 字符串中的引号会被转义为 `\"`。

| JSON 中显示 | 实际值（粘贴到输入框） |
|-------------|----------------------|
| `input[name=\"query\"]` | `input[name="query"]` |
| `#login-btn` | `#login-btn` |
| `body > div:nth-of-type(1) > a` | `body > div:nth-of-type(1) > a` |

简单规则：**去掉所有 `\` 就是实际的选择器**。

---

## 选择器 vs refid 以及模式选择

KBrowser 在 `refid` 和 `selector` (Locator) 上均提供了坐标模式与 JS 模式：

| 定位方式 | 操作方法 (坐标模式) | 操作方法 (JS 模式) | 特点与底层机制 |
|---------|-------------------|------------------|--------------|
| **refid** | `page.click(refid)`<br>`page.hover(refid)` | `page.jsClick(refid)`<br>`page.jsHover(refid)` | **从快照获取引用，操作时解析实时节点**。JVM 点击滚入后重新测量并预检遮挡。显式 JS 方法由宿主调用。 |
| **selector**<br>(Locator) | `page.locator(sel).click()`<br>`page.locator(sel).fill(val)` | `page.locator(sel).jsClick()`<br>`page.locator(sel).jsFill(val)` | **动态延迟解析**。每次操作时重新在 DOM 树中定位该元素。坐标模式计算其实时物理坐标进行交互。JS 模式直接对解析出的 DOM 节点执行 JS。适合复合表单填充、多步流转等稳定性要求高的场景。 |

### 如何选择

Agent 从快照获取 ref，调用 `page.click(refid)` 或 `browser_act`。宿主已有稳定的 CSS、XPath、角色或标签时可以用 Locator。页面外元素可以先用 `scrollIntoView(refid)`，也可以直接发起 ref 点击，由点击流程尝试滚入。

---

## 结构路径选择器详解

当节点没有 id、没有 data-testid 等稳定属性时，会生成结构路径：

```
body > div:nth-of-type(1) > div:nth-of-type(4) > div > div:nth-of-type(4) > ul > li:nth-of-type(9) > a
```

含义：从 `body` 开始，逐层描述每个祖先的标签名和在同类兄弟中的位置。

特点：
- **绝对唯一**：路径精确描述了从根到目标的完整结构
- **不依赖 class**：anti-bot 混淆 class 名不影响
- **DOM 结构敏感**：如果页面 DOM 结构发生变化（插入/删除节点），路径可能失效
- **适合即时使用**：快照后立即操作，不存储不复用

---

## 常见问题

**Q: 结构路径太长，会影响性能吗？**
A: 不会。`querySelector` 对结构路径的查找是 O(depth)，现代浏览器处理几十层嵌套也是微秒级。

**Q: 页面动态加载后选择器还有效吗？**
A: 如果 DOM 结构没变就有效。如果有新元素插入导致 nth-of-type 偏移，需要重新调用 `snapshot()` 获取新的选择器。

**Q: fill 有效但 type 无效？**
A: Agent 的 `fill` 设置输入框的值。Agent 的 `type` 先聚焦节点，再发送文本输入。两者产生的页面事件不同，可通过 `browser_get` 回读值。

**Q: occludedBy 字段有什么用？**
A: 它记录取快照时挡住节点中心点的元素。先处理遮挡，再重取快照。ref 点击会检查实际命中点。

**Q: 多个元素有相同的 name 属性怎么办？**
A: 不需要担心。选择器生成算法会验证唯一性，如果 `input[name="query"]` 匹配多个元素，会自动降级到结构路径，保证每个节点的 selector 只匹配自己。
