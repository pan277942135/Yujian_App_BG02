# R06 FINAL HANDOVER — Water World 背景 Demo V2.0 Round06 (含 R06-F Final Correction 本地源码收口)

## 当前状态（Round06-F Final Correction）

```
WATER_WORLD_BACKGROUND_3D_V2_ROUND06_F_FINAL_CORRECTION
最终状态：ROUND06_F_FINAL_CORRECTION_LOCAL_READY_FOR_USER_SUBMISSION
CI_STATUS：PENDING_USER_SUBMISSION
APK_STATUS：PENDING_USER_CI_ARTIFACT
TARGET_REPO：pan277942135/Yujian_App_BG (Main)
BASE_MAIN_SHA_AT_AUDIT：bf62f18909f05e5740a6896438f1edae2d92584f (导入源码 e1b9aa272d7aee5297498c3dd38cec449a8c59e4)
```

说明：
- 本沙箱在 Round06-F 基线（`ROUND06_F_LOCAL_CODE_READY_FOR_USER_SUBMISSION` / `184` 项单元测试）之上，完成了 Final Correction 专项修正（**P0-00** Uniform 绑定合同与全量故障冻结、**P0-01** Surface Resize 生命周期闭环、**P0-02** `05_TAB03_V2_DEFAULT` 当拍冻结快照与采集源真实区分、**P0-03** GL 线程静态资源运行时审计与 G12 零假阳性、**P0-04** 严格 `RenderMetadata` 校验）与 32 项新增专项回归测试（总计 **216** 项本地单元测试），未执行 `git commit` / `git push` / 远程 CI 触发 / 官方 CI APK 发布 / 真机验收。
- 所有 GitHub 提交、推送、CI Exact-head 构建与 HUAWEI CMS-AL20 真机验收均由用户在同步源码到 `pan277942135/Yujian_App_BG` `Main` 后完成。
- 下方保留的 `30032b6` / `49428674772` / `153 tests` 属于 **历史 Round06-D 阶段审计记录**，`ROUND06_F_LOCAL_CODE_READY_FOR_USER_SUBMISSION` / `184 tests` 属于 **Round06-F 初版基线记录**，均按历史归档保留。

原 Goal `YUJIAN_GLOBAL_WATER_BACKGROUND_3D_V2_0_GOAL_V1_0` 保持 ACTIVE，直到最终用户真机视觉与性能验收。

---

## Round06-F Final Correction 专项闭环（P0-00 ～ P0-04，当前本地源码变更）

1. **P0-00｜7 个 Shader Program Uniform 合同与完整 Init Failure 冻结**：`ShaderUniformContract` 为全部 7 个 Program 建立 `REQUIRED_ACTIVE` / `OPTIONAL_OPTIMIZED_OUT` / `CONTRACT_MISMATCH` / `TYPE_MISMATCH` 合同，修复 `NEUTRAL/WIREFRAME` `uTime` 与 `VOLUMETRIC` `uNear/uFar` 合法优化误阻断；`failInit()` 在释放资源前完整冻结 `InitFailureRecord` 15 项诊断字段并传递至 ViewModel/UI/Evidence，禁止仅输出 `FAILED gl=0x0`。
2. **P0-01｜Surface Resize 状态闭环与防陈旧过滤**：明确分离 `contextGeneration`、`surfaceOutputGeneration` 与验证状态；真尺寸变化时 `resize()` 重建 FBO 并原子调用 `invalidateSurfaceOutputVerification()` 同步重置 `firstFrameOutputVerified`/`firstValidFrameDrawn`/`outputEvidenceLevel`；重复同尺寸 `onSurfaceChanged` 不重置已验证状态；ViewModel 在 `RESOURCES_READY` 同步回退至 `STARTUP_PROTECTION_V1` 待新 PixelCopy 闭环后重新接管 V2，并拒绝旧 `surfaceGeneration` 的迟到回调。
3. **P0-02｜Evidence Snapshot 时序冻结与采集源隔离**：`EvidenceCaptureController.runAll()` 新增 `onShotCaptured` 回调，在 `05_TAB03_V2_DEFAULT` 完成当拍立即通过 `finalizeFrozenShot05Snapshot()` 冻结 GL 线程快照（早于 `06..15` 与 `restoreUserState`）；`01..04` V1/母版截图强制独立身份（`hostInstanceId=-1L`、`contextGeneration=0`、`capture_source=WINDOW_PIXELCOPY`）；明确区分 `PIXELCOPY_SURFACE` 与 `GL_READBACK_BACKUP`，阻止回退读像素通过 G12。
4. **P0-03｜GL 线程运行时静态资源审计与 G12 零假阳性**：`render()` 末执行 `runFrameStaticResourceAudit()` 逐 Pass 校验证实绑定的程序、纹理句柄与活跃 `sampler2D`（`StaticResourceAuditStatus`: `UNKNOWN` / `AUDIT_COMPLETE_NO_STATIC` / `STATIC_RESOURCE_SAMPLED` / `AUDIT_INCOMPLETE`），彻底移除 `static_plate_sampled=false` / `"NOT_SAMPLED"` 固定值；`G12` 对未完成审计、GL 错误、身份失配、SHA 不一致、回退采集源或静态纹理注入一律强制 `FAILED`/`NOT_RUN`，且 `independent_3d_output_is_pure_3d` 严格派生自 G12 结果。
5. **P0-04｜严格 RenderMetadata 与无静默回填**：`ValidationProfile.PURE_3D_DEFAULT` 对 `05_TAB03_V2_DEFAULT` 强制校验 6 个真实 3D Pass 齐全；`exportImmutable()` 与 `evaluateG12Gate()` 移除对 `snapshot.*` / `diagnostic.passOrder` 的静默回填并校验证实 PNG SHA-256。

---

## Round06-F 六项收口（初版基线保留，已继承）

1. **F01｜首帧 8 状态机与 V1/V2 接管修复**：严格区分 `NONE → RESOURCES_INITIALIZING → RESOURCES_READY → FIRST_FRAME_SUBMITTED → SURFACE_OUTPUT_VERIFYING → SURFACE_OUTPUT_VERIFIED → FAILED / RELEASED`；`FIRST_FRAME_SUBMITTED` 与 `SURFACE_OUTPUT_VERIFYING` 不再触发 `onReady(true)`、不再设置 `v2OutputVerified = true`、不促进 `TAB03_V2_ACTIVE`、不卸载 V1；同时 `WaterBackground3DHost` 置于 V1 Compose 图层下方并保持 `View.VISIBLE`，确保 `SurfaceHolder` 与 PixelCopy 可在 `STARTUP_PROTECTION_V1` 期间真实完成渲染与输出验证，验证通过后再卸载 V1 并释放缓存母版资源；失败/超时进入 `FAILED` + `TAB03_V2_FALLBACK`。
2. **F02｜真实首帧像素验证器 `SurfaceOutputImageValidator`**：替代伪占位 `(c and 0x00FFFFFF) != 0`；在独立 `HandlerThread("YujianPixelCopy")` 执行 PixelCopy（API 26+）及像素检验，拒绝全黑、全透明、纯单色、仅清屏青蓝 `RGB(87,212,240)` 及无空间对比度图像，并绑定实时 `hostInstanceId`、`contextGeneration`、`surfaceGeneration`、`frameId`、`executedPasses`，支持有限次重试与 `VERIFY_TIMEOUT_MS = 1800L` 超时。
3. **F03｜Host 生命周期闭环与防陈旧过滤**：修复 `releaseResources()` 先置 `destroyed = true` 导致 `V2LifecycleEvent.RELEASED` 永远被吞掉的问题，确保幂等且严格触发一次 `RELEASED`；退出/切换/重试/compare 时立即退休旧 `hostInstanceId`（加入 `retiredV2HostIds`）并清零当前 `v2HostInstanceId`；`Screen` 使用 `key(state.v2RetryToken)` + `onHostDisposed` 保证显式重试重建全新 Host；ViewModel 严格拒绝已退休 Host、非活跃 Host、过期 `contextGeneration` 回调。
4. **F04｜`EvidenceCaptureController` 15 张截图生产接线**：`YujianBackgroundLabScreen` `EXPORT V2.0 EVIDENCE` 在 `Dispatchers.Default` 上驱动完整 15 项 `STANDARD_SHOTS` 采集，含 V1/母版 Window PixelCopy（`01`..`04`）与 V2 `captureModeShotAsync`（`05`..`15`，含 `CAMERA_LEFT`/`RIGHT` 与 `VOLUME_LIGHT_ONLY`），每项等待 Mode 生效后真实帧并使用 `SurfaceOutputImageValidator` 校验与读取真实 IHDR 宽高，无 GPU 时诚实输出 `NOT_CAPTURED` 与 `.missing.json`，`finally` 保证还原用户状态且无 `Thread.sleep` 与 UI 阻塞。
5. **F05｜真实 6 Pass 隔离 + `STATIC_BACKGROUND_DISABLED` 锁 + 严格 G12**：渲染器严格记录并分离 `SURFACE_GEOMETRY`、`FLOOR_GEOMETRY`、`CAUSTICS`、`BUBBLES_3D`、`VOLUMETRIC_LIGHT`、`DEPTH_AWARE_COMPOSITE` 6 个真实 Pass，`neutralProgram` 不得记入 `CAUSTICS`，`PRESENT_BLIT` 不得记入几何层或 `water_body_scene_fbo`；`STATIC_BACKGROUND_DISABLED` 优先级高于 `compareOriginalMaster` 并锁定切换按钮；`G12_STATIC_BACKGROUND_INDEPENDENCE` 支持 `NOT_RUN` / `PENDING_REVIEW` / `FAILED` / `PASS` 四态，仅当非清屏真 3D 截图、6 层齐全、`!v1HostMounted`、无静态底图采样、身份一致且用户完成真机视觉确认时才允许 `PASS`。
6. **F06｜交付文档真实对齐**：同步更新 `R06_FINAL_HANDOVER.md`、`R06_FINAL_GATE_RESULTS.json` 并维护 `R06_F_LOCAL_HANDOVER.md`，保留历史阶段记录，当前 CI 与官方 APK 明确标注 `PENDING_USER_SUBMISSION` 与 `PENDING_USER_CI_ARTIFACT`。

详细说明见 `docs/scene3d/round06/R06_F_LOCAL_HANDOVER.md`。

---

## 本地验证结果（Round06-F Final Correction）

- `./gradlew :app:testDebugUnitTest`：**216 tests PASS**（原有 R06-A..E 164 + Round06-F 初版 20 = 184 + Final Correction 32）。
- `./gradlew :app:lintDebug`：**0 Error**。
- `./gradlew :app:compileDebugAndroidTestKotlin`：**PASS**。
- `./gradlew :app:assembleDebug`：**LOCAL_DEBUG_APK PASS**（仅作本地调试构建验证，非 GitHub CI Exact-head 正式包）。
- `CI_STATUS`：`PENDING_USER_SUBMISSION`（工作区无 `.git`，未提交/未触发远程构建）。
- `APK_STATUS`：`PENDING_USER_CI_ARTIFACT`（未触发远程 CI Release/Exact-head 产物）。

---

## 历史记录归档（Round06-A ~ Round06-E）

以下为早期 Round06-D / Round06-E 阶段的历史参考记录（已由本轮 Round06-F 源码更新取代，不可当作当前 Round06-F 的 CI / APK 结果）：

| 历史阶段 | 历史 Reference / SHA | 当时状态说明 |
| --- | --- | --- |
| 冻结基线 | `780f3a5ecbd3492ff912cecc1852e23b3fd5ced6` | 历史 Round06 起始基线 |
| R06-A | `c5be1181676c91e9252c9ab4ff96b16376cf1005` | 历史 首帧机制阶段提交 |
| R06-B | `49b8bc2d4e576ccf646977a266c6bb41b8fb825d` | 历史 几何/深度/光学阶段提交 |
| R06-C | `5806c04c6ae21977cbf4b70843d0451b2a5f2760` | 历史 真实计时/质量/重置阶段提交 |
| R06-D (历史 CI Run `49428674772`) | `30032b6cfc7e34ca52f16f9c67100db050b0e7cb` | 历史 APK/CI 记录（当时 153 tests；非本轮 Round06-F 产物） |
| R06-E (Main 审计基线) | `bf62f18909f05e5740a6896438f1edae2d92584f` | `pan277942135/Yujian_App_BG` `Main` 审计基线（164 tests） |

## 未决 / 需用户提交后在真机完成

1. 由用户将当前本地 Round06-F 变更同步并提交至 `pan277942135/Yujian_App_BG` `Main`，运行 CI 获取新 Exact-head APK。
2. 在 **HUAWEI CMS-AL20** 真机安装新 APK，执行 V2 独立渲染、`EXPORT V2.0 EVIDENCE` 15 张截图采集与 `G10`/`G11`/`G12` 视觉与性能验收。
3. 物理机验收前不得在文档或交付报告中声明真机 PASS。

## 冻结成果保留确认

GLES3 Renderer、WaterScene3D/相机、64×64 水面/48×48 水底网格、真实 Depth Texture、独立 Wireframe VAO、vec3 count=1、距离散射积分、Tab01/02/03 V1 对比、原有 164 项测试、Python/签名/CI/Exact-head 机制、母版字节（`96fc73374a5cb0f4a704631e381d6bc1e4f443c4d4257b67c46c4f0083f53bea`）——全部保留。

