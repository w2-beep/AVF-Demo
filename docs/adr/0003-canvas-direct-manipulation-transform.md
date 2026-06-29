# 画布直接操作 Clip 的 Layout transform（选中即可拖/缩/转）

## Context

剪映里选中一个 clip,画布上该 clip 会出现选框,可单指拖动(位移)、双指捏(等比缩放)、双指转(旋转)、拖右下角手柄(缩放+旋转),实时跟手。底层 `avf::Editor` 已具备这套**相似变换**能力(`ClipTransform`:绕 fitted box 中心的等比缩放 + 像素纵横比校正旋转 + 画布归一化位移,ADR-0034),且每帧合成时直接从活动 `TrackClip` 的静态标量 `scale/translate_x/translate_y/rotation_deg` 取值(`render_plan_synth` 的 `eval_channel`:曲线为空时用静态标量)。但既有 host→native 通路只有"重新 add + reconcile"(ADR-0002),没有"对活动 clip 直接改 transform"的实时通路。

## Decision

新增一条**绕过 reconcile 的实时 transform 通路**,只用于画布直接操作:

- native:`Editor::setClipTransform(id, scale, tx, ty, rot)` 按 id 找到活动 Compositor 里的 `TrackClip`,改其**静态标量**(transform 曲线保持为空,使静态标量始终生效),并置 `tl_repaint_request` 唤醒时间线 worker;暂停态走 `repaint_only → present_at → sample_composite` 重新合成当前帧,播放态每帧本就重读标量。不重解码、不重建图。
- host:拖动手势期间每帧调 `setClipTransform`(实时跟手),选框 overlay 由本地拖动态驱动;**手指抬起**才把最终 transform 写回不可变 `EditClip` 并压**一条** undo 记录,且**不触发 rebuild/reconcile**(值已生效,避免闪帧)。
- 持久化兜底:`addClipFull` 增加静态 transform 入参,`TimelineEngine` 重建时从 `EditClip` 带下去,这样任何结构性编辑触发的 rebuild 都不会让 transform 丢失或回弹。
- 选框几何对齐真实画面:导入时探测源像素宽高存入 `EditClip`,host 端按源宽高比算 base-fit 矩形当选框;因预览面板宽高比 == 画布宽高比,Compose `graphicsLayer` 的旋转/缩放/位移与 native 像素级一致。
- 选中 clip 时若播放头不在其区间内,自动 seek 进该 clip,保证选框可操作。

## Considered Options

- **A 松手提交**:拖动只动 Compose 选框,抬手才 reconcile 应用。实现最简,但拖动中画面不跟手,与剪映手感差距大。
- **B 实时通路(本决策)**:加 native 轻量 setter,拖动每帧推下去,画面实时变换。
- **C 每帧 reconcile**:拖动中每次都重新 add + reconcile。每帧整条时间线 diff + 重建 descriptor,卡顿且与热重建路径 churn 冲突。

选 B:这是唯一能给出剪映"实时跟手"手感、又不引入每帧重建开销的方案。

## Consequences

- transform 成为**唯一绕过"不可变 EditProject → rebuild"主管线**的编辑动作(其余编辑都走 ADR-0001/0002)。代价是 native 活动 clip 的标量与 `EditClip` 之间多了一段短暂的"领先"窗口(拖动中 native 已变、project 未变),靠手势结束时的一次提交对齐;两者最终值必须一致,否则下次 rebuild 会回弹。
- `setClipTransform` 在 JNI 线程改、worker 线程读,需要线程安全(锁或命令投递)。
- Phase 1 只接视频 clip 与"静态" transform(不含关键帧动画);通路按 id 通用,文字/画中画、角点四向手柄、关键帧动画后续接入几乎零成本。
- **Phase 2 接入 Text Clip 与 Freeze**:`setClipTransform` 按 id 通用,Text Clip / Freeze 在 native 同样是带 transform 标量的活动 clip,实时通路零改动直接复用。差异只在**选框几何**:Video/Freeze 有源像素宽高,选框按 aspect-fit 矩形;Text Clip 无源像素,选框退化为按渲染文字纹理的 dst 矩形(`fittedRect` 在 `sourceWidth/Height<=0` 时回落到整 dst 矩形)。Freeze(定格)纯 host 拼装(`before|freeze|after`,后端 `freezeDurationUs` 已具备),不需新后端。
- **Image Clip(图片文件导入)已作为独立后端切片落地(avf ADR-0040)**:`thirdparty/ffmpeg` 构建确实未编入 `image2` demuxer / `png/webp` decoder,故引入 stb_image 新增 **Image Pass**(解码→GL 纹理,按 uri 缓存),镜像 Text Pass 的注入通路;Image Clip 与 Text Clip 一样是「无解码源 + Pass 注入」的 still,canvas 实时通路零改动复用。选框几何:Image Clip 导入时用 `BitmapFactory` 探测像素宽高存入源宽高,选框直接 aspect-fit hug 图片(无需 native measure)。
- **选中即定位到该 clip 的可见帧,必须按合成帧网格对齐**:host 时间线是微秒,但 native seek 经过两层向下取整(`seekMs` 微秒→毫秒,worker 再把目标 `snap_to_grid` 到 `k·frameUs` 合成帧)。分割点落在两个网格帧之间时,直接 seek 到 `clip.start` 会被取整回**前一个 clip** 的网格帧,导致 active clip 选错——画面内容像是切了,但用的是上一个 clip 的 transform("内容变了位置没变")。因此 `onSelect` 的自动 seek 用 native 实际会合成的网格帧判断是否需要 seek,并把目标定到**第一个 ≥ `clip.start` 的合成帧 + 半帧**,保证两层取整后仍落在该 clip 区间内。
