---
name: image-generation
description: 使用 Waker 后端原生工具 `generate_image` 安全生成高质量图片，自动保存到 `outputs/` 目录并同步为线程 Artifact 供用户直接预览。适用于海报、插画、UI 概念图、PPT 配图、头像与视觉素材创作。
---

# 图像生成（Image Generation）

## 核心原则与安全规范

1. **直接调用原生工具**：当需要生成图片时，必须直接调用 Waker 后端提供的原生工具 `generate_image`，不要通过 `bash` 或自定义脚本去请求外部生图接口。
2. **严禁接触或泄露密钥**：严禁在 bash 沙箱中读取环境变量、配置文件或任何 API Key/Token，也严禁在回复或脚本中输出密钥信息。后端已安全托管生图服务的鉴权与调用。
3. **自动落盘与预览**：`generate_image` 执行成功后，图片会自动保存到当前线程工作区的 `outputs/` 目录，并自动同步注册为线程 Artifact，用户可在界面中直接预览与下载。

## 工具调用说明

调用原生工具：`generate_image`

| 参数 | 必填 | 说明 | 示例 |
| :--- | :---: | :--- | :--- |
| `prompt` | 是 | 清晰、具体的英文或中文生图提示词（推荐英文以获得更稳定的细节控制） | `"Minimalist isometric 3D illustration of a glowing glass server cube..."` |
| `size` | 否 | 目标分辨率或画幅尺寸（按场景选择横版、竖版或方形，如 `1024x1024`、`1792x1024`、`1024x1792`） | `"1024x1024"` |
| `filename` | 否 | 输出文件名（语义化命名，使用小写字母、数字与连字符，如 `hero-banner.png`） | `"product-hero.png"` |

### 推荐画幅选择
- **头像 / 图标 / 社交媒体配图**：`1024x1024`（1:1 方形）
- **PPT 封面 / 网页横幅 / 宽屏配图**：`1792x1024` 或 `16:9` 对应的宽屏尺寸
- **海报 / 移动端壁纸 / 竖版信息图**：`1024x1792` 或 `9:16` 对应的竖屏尺寸

## 高质量 Prompt 编写规范

编写 `prompt` 时，建议按以下五个维度组织描述，避免空洞形容词（如仅写 "好看的图"）：

1. **主体（Subject）**：明确核心对象、动作、材质与关键细节（例如人物姿态、产品形态、场景核心元素）。
2. **风格（Style）**：指定视觉风格与媒介质感（如 `editorial photography`、`minimalist vector illustration`、`3D octane render`、`watercolor painting`、`architectural blueprint`）。
3. **构图（Composition）**：说明景别、视角与空间布局（如 `wide shot`、`close-up`、`isometric view`、`rule of thirds`、`centered subject with generous negative space`）。
4. **光线（Lighting）**：刻画光源方向、软硬程度与氛围（如 `soft diffused studio lighting`、`golden hour rim light`、`dramatic chiaroscuro`、`ambient volumetric glow`）。
5. **色调（Color Palette）**：限定主色、辅色与对比度（如 `warm terracotta and cream palette`、`cool slate blue with subtle cyan accents`、`muted pastel tones`）。

### Prompt 模板示例

```text
[主体与细节], [风格与质感], [构图与视角], [光线与氛围], [色调与配色], high detail, clean composition, no watermark, no garbled text
```

## 工作流建议

1. 明确用户的用途（如 PPT 配图、博客封面、产品概念图）并确定合适的 `size` 与语义化 `filename`。
2. 根据上述五要素将用户需求扩写为高质量 `prompt`；若图中需要留白用于后续排版文字，明确说明 `clean negative space`。
3. 调用 `generate_image` 生成图片。
4. 在最终回复中简明告知用户图片已生成并保存至 `outputs/<filename>`（同时已同步为可预览的 Artifact），必要时可根据用户反馈迭代微调 `prompt` 重新生成。
