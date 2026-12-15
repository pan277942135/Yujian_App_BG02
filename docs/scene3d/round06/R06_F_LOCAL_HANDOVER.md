# Round06-F 本地源码收口交接说明（含 Final Correction）

- **状态：** `ROUND06_F_FINAL_CORRECTION_LOCAL_READY_FOR_USER_SUBMISSION`（原 Round06-F 基线：`ROUND06_F_LOCAL_CODE_READY_FOR_USER_SUBMISSION`）
- **CI 状态：** `PENDING_USER_SUBMISSION`
- **APK 状态：** `PENDING_USER_CI_ARTIFACT`（已执行本地 `assembleDebug` 验证，非 CI Exact-head 正式包）
- **目标仓库与分支：** `pan277942135/Yujian_App_BG` / `Main`
- **本地开发对比基线 SHA：** `bf62f18909f05e5740a6896438f1edae2d92584f`（导入基线 `e1b9aa272d7aee5297498c3dd38cec449a8c59e4`；工作区无 `.git`）
- **本地单元测试总量：** `216`（R06-A..E 原有 164 + Round06-F 初版 20 = 184 + Final Correction 新增 32 项）

## Final Correction 专项修复（P0-00 ～ P0-04）

1. **P0-00 Uniform 绑定合同与初始化故障完整冻结**
   - 文件：`ShaderUniformContract.kt`、`WaterScene3DRenderer.kt`、`WaterBackground3DHost.kt`、`EvidenceZipExporterV2.kt`、`YujianBackgroundLabViewModel.kt`
   - 对 7 个 Shader Program 基于 `glGetProgramiv`/`glGetActiveUniform`/`glGetUniformLocation` 实施 `REQUIRED_ACTIVE`、`OPTIONAL_OPTIMIZED_OUT`、`CONTRACT_MISMATCH`、`TYPE_MISMATCH` 校验；修复 `NEUTRAL/WIREFRAME` `uTime` 与 `VOLUMETRIC` `uNear/uFar` 合法优化误阻断；`failInit()` 在资源释放前冻结完整 `InitFailureRecord` 并导出至 UI 与 `init_failure_diagnostics.json`。
2. **P0-01 Surface Resize 状态闭环与防陈旧过滤**
   - 文件：`WaterScene3DRenderer.kt`、`WaterBackground3DHost.kt`、`YujianBackgroundLabViewModel.kt`
   - 分离 `contextGeneration`、`surfaceOutputGeneration` 与验证状态；真尺寸变化时重置 `firstFrameOutputVerified` / `firstValidFrameDrawn` / `outputEvidenceLevel` 与 ViewModel `v2OutputVerified`，重复同尺寸不降级已就绪状态，拒绝旧 `surfaceGeneration` 迟到事件。
3. **P0-02 Evidence Snapshot 当拍冻结与采集源隔离**
   - 文件：`EvidenceCaptureController.kt`、`V2EvidenceExportCoordinator.kt`、`WaterBackground3DHost.kt`、`YujianBackgroundLabScreen.kt`
   - `05_TAB03_V2_DEFAULT` 采集当拍立即冻结运行时快照；`01..04` V1/母版强制独立身份（`hostInstanceId=-1L`、`WINDOW_PIXELCOPY`）；严格区分 `PIXELCOPY_SURFACE` 与 `GL_READBACK_BACKUP`，阻断回退读像素误过 G12。
4. **P0-03 GL 线程运行时静态资源审计与 G12 零假阳性**
   - 文件：`WaterScene3DRenderer.kt`、`EvidenceZipExporterV2.kt`
   - 渲染末执行 `runFrameStaticResourceAudit()` 输出真实 `StaticResourceAuditStatus`（`UNKNOWN` / `AUDIT_COMPLETE_NO_STATIC` / `STATIC_RESOURCE_SAMPLED` / `AUDIT_INCOMPLETE`）；`G12` 未完成审计/存在 GL 错误/身份失配/静态采样/SHA 不一致一律输出 `NOT_RUN` 或 `FAILED`，`independent_3d_output_is_pure_3d` 严格派生自 G12。
5. **P0-04 严格 RenderMetadata 与无静默回填**
   - 文件：`SurfaceOutputImageValidator.kt`、`EvidenceZipExporterV2.kt`
   - `PURE_3D_DEFAULT` 强制校验 6 个真实 3D Pass 齐全；移除导出与 G12 对 `snapshot.*` 的回填补齐并校验 PNG SHA-256。

## 本轮基础修复范围（F01–F06，保留）

1. **F01 首帧状态机与 V1/V2 接管**
   - 文件：`WaterBackground3DHost.kt`、`WaterScene3DRenderer.kt`、`YujianBackgroundLabViewModel.kt`、`YujianBackgroundLabScreen.kt`、`LabControlSheet.kt`
   - 8 态首帧状态机：`NONE`、`RESOURCES_INITIALIZING`、`RESOURCES_READY`、`FIRST_FRAME_SUBMITTED`、`SURFACE_OUTPUT_VERIFYING`、`SURFACE_OUTPUT_VERIFIED`、`FAILED`、`RELEASED`。
   - `FIRST_FRAME_SUBMITTED` 与 `SURFACE_OUTPUT_VERIFYING` 严禁触发 `onReady(true)`、不得设置 `v2OutputVerified = true`、不得升级 `TAB03_V2_ACTIVE` 或卸载 V1。
   - Compose 中将 `WaterBackground3DHost` 放在 `WaterBackgroundHost` 之前并用 `key(state.v2RetryToken)` 包裹，在保持 `GLSurfaceView` `VISIBLE`（确保 `SurfaceHolder` 正常初始化并可执行 PixelCopy）的同时由 V1 遮盖启动阶段，直至 `SURFACE_OUTPUT_VERIFIED` 才卸载 V1。

2. **F02 真实首帧 PixelCopy + `SurfaceOutputImageValidator`**
   - 文件：`SurfaceOutputImageValidator.kt`、`WaterBackground3DHost.kt`
   - 使用后台 `HandlerThread("YujianPixelCopy")` 异步采集并校验证实图像，彻底删除 `(c and 0x00FFFFFF) != 0` 占位逻辑。
   - 拒绝全黑、全透明、纯单色、GL 清屏青蓝 `RGB(87,212,240)` 及低空间方差帧，并校验实时 `hostInstanceId`、`contextGeneration`、`surfaceGeneration`、`frameId`、`executedPasses`，支持有限次重试与超时失败退回。

3. **F03 Host 生命周期与防陈旧回调**
   - 文件：`WaterBackground3DHost.kt`、`YujianBackgroundLabViewModel.kt`、`YujianBackgroundLabScreen.kt`
   - 修复 `releaseResources()` 先置 `destroyed = true` 导致 `RELEASED` 被吞掉的缺陷；现幂等且严格发射一次 `RELEASED` 事件并退出后台线程、`queueEvent { renderer3d.release() }`。
   - 切换 Tab、V1/V2、Master 对比或重试时将旧 Host 写入 `retiredV2HostIds`，严格过滤过期 `hostInstanceId` 与历史 `contextGeneration` 回调。

4. **F04 `EvidenceCaptureController` 15 张截图生产接线**
   - 文件：`EvidenceCaptureController.kt`、`V2EvidenceExportCoordinator.kt`、`YujianBackgroundLabScreen.kt`、`WaterBackground3DHost.kt`、`WaterScene3D.kt`、`WaterLabModels.kt`
   - `EXPORT V2.0 EVIDENCE` 在 `Dispatchers.Default` 异步执行 15 项 `STANDARD_SHOTS` 状态机（含 V1/Master 与 V2 全部调试视角、`CAMERA_LEFT`/`RIGHT`、`VOLUME_LIGHT_ONLY`），等待真实新帧并经 `SurfaceOutputImageValidator` 解码/读取 IHDR 宽高，无 GPU 时诚实写 `NOT_CAPTURED` 与 `.missing.json`，`finally` 保证还原用户参数与状态。

5. **F05 真实 6 Pass 记录与 G12 独立性修复**
   - 文件：`WaterScene3DRenderer.kt`、`EvidenceZipExporterV2.kt`、`YujianBackgroundLabViewModel.kt`、`YujianBackgroundLabScreen.kt`
   - 严格区分并记录 `SURFACE_GEOMETRY`、`FLOOR_GEOMETRY`、`CAUSTICS`、`BUBBLES_3D`、`VOLUMETRIC_LIGHT`、`DEPTH_AWARE_COMPOSITE`，拒绝把 `neutralProgram` 计作 `CAUSTICS` 或把 `PRESENT_BLIT` 计作 `water_body_scene_fbo`。
   - `STATIC_BACKGROUND_DISABLED` 覆盖并禁用 `compareOriginalMaster`。
   - `G12_STATIC_BACKGROUND_INDEPENDENCE` 严格输出 `NOT_RUN` / `PENDING_REVIEW` / `FAILED` / `PASS`。

6. **F06 文档与验证**
   - 历史 `R06-A`～`R06-E` 提交链和 `30032b6` / `49428674772` 记录仅作为历史参考保留，明确当前 Round06-F Final Correction 的 CI 与官方 APK 均为用户待提交与待构建状态。
