# Liquid Glass Android

基于 [liquidglass.onemorethink.dev](https://liquidglass.onemorethink.dev/docs)（MIT）移植的独立可复用 **Android 原生 Kotlin View 液态玻璃组件库 + 交互演示 Demo**。

- **零 Compose 依赖**、**零第三方图形库**（`:liquidglass` 仅依赖 `androidx.core:core-ktx` 和 `androidx.annotation`）
- **API 33+（Android 13+）真物理折射**：使用原生 **AGSL `RuntimeShader`** 实现圆角 SDF、斜面法线、径向放大、边缘折射与 R/G/B 色散、圆盘磨砂、高光边缘、焦散、触控跟随光斑和 Metaball 液滴融合（`smin`）
- **API 26–32 自动优雅降级**：使用多层 Canvas 磨砂 + 方向性高光描边 + 阴影，并保持完全相同的阻尼弹簧物理
- **静止零开销**：弹簧收敛后动画回调立即停止；自动遵守系统“移除动画”无障碍设置（`ValueAnimator.areAnimatorsEnabled()`）

## 目录结构

- `liquidglass/` — 独立 Android Library Module（`dev.liquidglass`）
  - `core/` — 弹簧物理、主题 Token、AGSL 着色器、`GlassBackdropLayout` 实时底图采集、`GlassRenderer`、`GlassSurfaceView`、`GlassCounter`、`GlassSwapText`、`GlassIcons`
  - `components/` — 全部 **22** 个组件
- `demo/` — 交互演示 App（`dev.liquidglass.demo`），可切换 Aurora / Grid 背景、浅色 / 深色主题、`HYBRID / LIQUID / CLEAR / FROSTED` 表面材质

## 已移植的全部 22 个组件

| # | 动词 | 组件 | 说明 |
|---|---|---|---|
| 01 | Press | `GlassButton` | 触控弹簧膨大、高光跟随、折射底图 |
| 02 | Merge | `GlassActionButton` | 箭头液滴融进主胶囊 → 旋转 → 自绘对勾 |
| 03 | Travel | `GlassTabs` | 分段控件镜头滑块，拖动放大并弯曲底下文字 |
| 04 | Navigate | `GlassTabBar` | 底部浮动导航栏，拖过两端整条橡皮筋拉伸回弹 |
| 05 | Flow | `GlassBadge` | 跑马灯文字流经玻璃胶囊并在边缘折射弯曲 |
| 06 | Drag | `GlassSlideToConfirm` | 滑块随速度拉伸形变，支持快滑确认 |
| 07 | Hold | `GlassCard` | 玻璃容器卡片（支持 frosted / clear / hybrid / liquid） |
| 08 | Slide | `GlassSlider` | 拖动时滑块展开为宽透镜折射刻度轨道 |
| 09 | Flip | `GlassSwitch` | 切换途中旋钮膨大成透明水珠透镜 |
| 10 | Tick | `GlassCheckbox` | 玻璃方/圆复选框，对勾自绘 |
| 11 | Stretch | `GlassSelect` | 下拉菜单与按钮间拉伸液态颈部后断开 |
| 12 | Share | `GlassButtonGroup` | 多按钮共享同一块连续玻璃本体与光斑 |
| 13 | Open | `GlassDropdownMenu` | 下拉操作菜单 |
| 14 | Unfold | `GlassPopover` | 按钮原地展开为小浮层面板 |
| 15 | Grow | `GlassMenu` | 按钮玻璃平滑生长为完整上下文菜单 |
| 16 | Find | `GlassSearch` | 空闲时分步长出辅助液滴，输入时收拢并弹出清除液滴 |
| 17 | Type | `GlassInput` | 输入内容后右侧液滴分离为清除按钮 |
| 18 | Rise | `GlassDialog` | 遮罩 + 弹簧过冲升起的玻璃弹窗 |
| 19 | Expand | `GlassAccordion` | 胶囊平滑展开为卡片并推开兄弟项 |
| 20 | Arrive | `GlassToaster` | 到达时页面微倾、堆叠折叠、点击展开、横滑关闭 |
| 21 | Spin | `GlassDateReel` | 惯性滚轮 + 指数衰减 + 玻璃透镜选中带 + 触觉反馈 |
| 22 | Turn | `GlassSweep` | AGSL 全屏色波畸变转场 |

另附辅助组件：`GlassCounter`（滚动数字鼓）、`GlassSwapText`（逐字模糊淡入切换）。

## 接入其他项目

1. 在宿主项目的 `settings.gradle.kts` 中引入 `:liquidglass`：
   ```kotlin
   include(":liquidglass")
   project(":liquidglass").projectDir = file("/Users/sumingming/repository/liquid-glass-android/liquidglass")
   ```
2. 在 App 的 `build.gradle.kts` 添加依赖：`implementation(project(":liquidglass"))`（或直接拷贝 `liquidglass/src/main/java/dev/liquidglass/`）。
3. 在页面外层包一层 `GlassBackdropLayout`，内部的玻璃按钮/卡片即可自动读取真实底图像素进行折射。

## 构建与安装

```bash
./gradlew :demo:assembleDebug
adb install -r demo/build/outputs/apk/debug/demo-debug.apk
```

## 开源协议

MIT License，完整版权声明（含原作者 bilalgursen、Glass HQ、unzoid、ktiays）见 [LICENSE](LICENSE)。
