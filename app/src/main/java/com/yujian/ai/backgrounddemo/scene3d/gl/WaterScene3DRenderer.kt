package com.yujian.ai.backgrounddemo.scene3d.gl

import android.opengl.EGL14
import android.opengl.GLES30
import com.yujian.ai.backgrounddemo.scene3d.WaterScene3D
import com.yujian.ai.backgrounddemo.scene3d.bubbles.WaterBubble3DSystem
import com.yujian.ai.backgrounddemo.scene3d.quality.WaterQualityController
import com.yujian.ai.backgrounddemo.scene3d.telemetry.FramebufferContract
import com.yujian.ai.backgrounddemo.scene3d.telemetry.WaterFrameProfiler

/**
 * Real GLES3 renderer for Water World V2 (R05 audit-closure).
 *
 * R05 fixes wired here:
 *  B01  surface uDeform=1 / floor uDeform=0 with real uModel and per-mesh base height
 *  B02  all vecN uniforms uploaded with count=1 (or glUniformNf); binding validated
 *  B03  real sampler-able DEPTH_COMPONENT24 texture; world reconstruction for ray interval
 *  B04  single-scattering distance integral; depth-aware composite; no duplicate strength
 *  B05  one shared wave field (GPU uniforms from WaterScene3D) drives surface/caustics/volume
 *  B06  underwater-oriented Fresnel/Snell/TIR with energy conservation
 *  B08  profiler + quality controller wired into real render stages
 *  B09  context generation, sole GPU owner, staged READY, immutable diagnostic snapshots
 *  B10  separate triangle/wireframe VAOs (no element-buffer state pollution)
 *  B11  bubble distance attenuation into instance data + light-coupled highlight
 */
class WaterScene3DRenderer(val scene: WaterScene3D) {

    enum class DebugMode(val code: Int) {
        NEUTRAL(0), DEPTH(1), NORMAL(2), WIREFRAME(3), CAUSTICS_ONLY(4), OPTICS_ONLY(5), VOLUME_LIGHT_ONLY(6);
        companion object { fun from(code: Int) = entries.find { it.code == code } ?: NEUTRAL }
    }

    /**
     * R06-A (C01/C05): fine-grained lifecycle. CRITICAL invariant — a framebuffer-ready renderer
     * MUST be able to render before any frame is submitted. The terminal `ready` flag is NEVER the
     * render gate; [canRender] is derived from real resource conditions only, breaking the old
     * FRAMEBUFFERS_READY -> (ready==false) -> no render -> no FIRST_VALID_FRAME circular dependency.
     */
    enum class ReadyStage {
        NONE, CONTEXT_READY, SHADERS_READY, GEOMETRY_READY, WAITING_SURFACE_SIZE,
        FRAMEBUFFERS_READY, FIRST_VALID_FRAME_SUBMITTED, SURFACE_OUTPUT_VERIFYING,
        FIRST_FRAME_OUTPUT_VERIFIED, FIRST_FRAME_PRESENTED, RENDERER_READY, FAILED, RELEASED
    }

    /** R06-A §04.4: honest evidence levels; never fabricate a higher level than actually obtained. */
    enum class OutputEvidenceLevel {
        NONE, DRAW_SUBMITTED, GPU_OUTPUT_VERIFIED, SURFACE_OUTPUT_VERIFIED, DISPLAY_PRESENT_VERIFIED
    }

    /** R06-A §04.5: immutable snapshot captured when the startup watchdog trips. */
    data class StartupStall(
        val lastStage: String,
        val contextGeneration: Int,
        val programCount: Int,
        val surfaceWidth: Int,
        val surfaceHeight: Int,
        val fboComplete: Boolean,
        val frameAttempts: Int,
        val executedPasses: List<String>,
        val glError: Int,
        val reason: String,
        val atNanos: Long,
    )

    private var res = WaterGpuResourceManager()
    private var neutralProgram = 0
    private var surfaceOpticsProgram = 0
    private var causticsProgram = 0
    private var wireProgram = 0
    private var volumetricProgram = 0
    private var compositeProgram = 0
    private var bubbleProgram = 0
    private var surfaceGpu: WaterGpuResourceManager.MeshGpu? = null
    private var floorGpu: WaterGpuResourceManager.MeshGpu? = null
    private var depthFbo: WaterGpuResourceManager.FboGpu? = null
    private var volumetricFbo: WaterGpuResourceManager.FboGpu? = null
    private var bubbleGpu: WaterGpuResourceManager.BubbleGpu? = null

    private val bubbles = WaterBubble3DSystem(maxCapacity = 48, seed = 42L)
    private var currentFbContract = FramebufferContract(1080, 2400, 0.5f)

    /** R06-E/F P0-03: runtime static-resource & sampler binding audit status. */
    enum class StaticResourceAuditStatus {
        UNKNOWN,
        AUDIT_COMPLETE_NO_STATIC,
        STATIC_RESOURCE_SAMPLED,
        AUDIT_INCOMPLETE,
    }

    /** B09: increment on every successful context init; stale handles carry an old generation. */
    @Volatile var contextGeneration: Int = 0
        private set
    /** P0-01: explicit surface output generation, distinct from contextGeneration and verification state. */
    @Volatile var surfaceOutputGeneration: Int = 0
        private set
    @Volatile var readyStage: ReadyStage = ReadyStage.NONE
        private set
    @Volatile var staticResourceAuditStatus: StaticResourceAuditStatus = StaticResourceAuditStatus.UNKNOWN
        private set

    /**
     * R06-A (C01): the ONLY gate the host uses before calling render().
     * Derived from actual conditions — NEVER from a terminal `ready` flag, which would re-create
     * the circular dependency. All conditions are observable without drawing a frame.
     */
    val canRender: Boolean
        get() = readyStage != ReadyStage.FAILED && readyStage != ReadyStage.RELEASED &&
            readyStage != ReadyStage.NONE &&
            contextGeneration > 0 &&
            surfaceWidth > 1 && surfaceHeight > 1 &&   // reject 1x1 placeholder targets
            !blockingInitError &&
            allProgramsLinked &&
            surfaceGpu != null && floorGpu != null &&
            bubbleGpu != null &&
            depthFbo?.complete == true

    /** R06-A: terminal flags separated from [canRender]. */
    val firstFrameSubmitted: Boolean get() = firstValidFrameDrawn
    @Volatile var firstFrameOutputVerified: Boolean = false
        private set
    val rendererReady: Boolean get() = readyStage == ReadyStage.RENDERER_READY
    @Volatile var outputEvidenceLevel: OutputEvidenceLevel = OutputEvidenceLevel.NONE
        private set

    /** Backward-compatible terminal view; the host no longer uses this as a render gate. */
    val ready: Boolean get() = rendererReady || readyStage == ReadyStage.FIRST_FRAME_PRESENTED

    @Volatile var surfaceWidth: Int = 0
        private set
    @Volatile var surfaceHeight: Int = 0
        private set

    /** R06-A §04.5: startup watchdog, independent of the render loop. */
    @Volatile var startupStall: StartupStall? = null
        private set
    private var frameAttempts: Int = 0
    private var blockingInitError: Boolean = false
    private var allProgramsLinked: Boolean = false

    /** Last REAL GL error sampled at a diagnostic point (init / first frame), not a stale cache. */
    @Volatile var lastSampledGlError: Int = GLES30.GL_NO_ERROR
        private set

    var initializedAtMs: Long = 0L
        private set
    @Volatile var firstValidFrameDrawn: Boolean = false
        private set
    var debugMode: DebugMode = DebugMode.NEUTRAL
    var evidenceFboEnabled: Boolean = true
    var opticsEnabled: Boolean = true
    var volumetricEnabled: Boolean = true
    var volumetricScale: Float = 0.5f
    var bubblesEnabled: Boolean = true
    var lastCpuSubmitMs: Float = 0f
        private set

    /** B08: profiler & quality are owned by the renderer, sampled from the real GL render path. */
    val profiler = WaterFrameProfiler()
    /** C04: real async GPU query wrapper; only real query results reach profiler.gpu_execution. */
    private val gpuTimer = com.yujian.ai.backgrounddemo.scene3d.telemetry.GpuTimer(profiler)
    val quality = WaterQualityController()
    var autoQualityEnabled: Boolean = false

    private val passOrder = mutableListOf<String>()
    private val auditedPassPrograms = LinkedHashMap<String, Int>()
    private val auditedPassTextures = LinkedHashMap<String, List<String>>()
    private val auditedUnexpectedBindings = mutableListOf<String>()
    @Volatile private var auditedStaticResourceSampled: Boolean = false
    private val locCache = HashMap<Pair<Int, String>, Int>()
    private var uniformBindingErrors = mutableListOf<String>()
    /** B13: GPU capabilities captured once per context on the GL thread; immutable for evidence. */
    private var cachedGpuCapabilities: Map<String, Any> = mapOf("gpu_vendor" to "NOT_CAPTURED_NO_GL_CONTEXT")

    /** R06-F P0-00: per-program compile statuses, uniform validation report, and frozen init failure. */
    private val programHandles = LinkedHashMap<ShaderUniformContract.ShaderProgramId, Int>()
    private val compileStatuses = LinkedHashMap<ShaderUniformContract.ShaderProgramId, ShaderUniformContract.ProgramCompileStatus>()
    @Volatile var lastUniformValidationReport: ShaderUniformContract.UniformValidationReport? = null
        private set
    @Volatile var frozenInitFailure: ShaderUniformContract.InitFailureRecord? = null
        private set

    // Production defaults; overridden only by JVM/Robolectric unit tests without a GPU context.
    internal var uniformIntrospector: ShaderUniformContract.GlProgramUniformIntrospector =
        ShaderUniformContract.GLES30ProgramUniformIntrospector
    internal var programCompiler: ((ShaderUniformContract.ShaderProgramId, String, String) -> ShaderUniformContract.ProgramCompileStatus)? =
        null
    internal var glErrorProvider: (() -> Int) = {
        val hasCtx = try {
            val ctx = EGL14.eglGetCurrentContext()
            ctx != null && ctx != EGL14.EGL_NO_CONTEXT
        } catch (_: Throwable) {
            false
        }
        if (hasCtx) GLES30.glGetError() else GLES30.GL_NO_ERROR
    }
    internal var glContextSetupHook: (() -> Unit)? = null
    @androidx.annotation.VisibleForTesting
    internal var testFboCreator: ((Int, Int) -> WaterGpuResourceManager.FboGpu)? = null
    @androidx.annotation.VisibleForTesting
    internal var testUnexpectedStaticTextures: List<String> = emptyList()

    @androidx.annotation.VisibleForTesting
    internal fun seedDummyGpuHandlesForUnitTest() {
        surfaceGpu = WaterGpuResourceManager.MeshGpu(1, 1, 1, 1, 1, 6, 6, "surface_test")
        floorGpu = WaterGpuResourceManager.MeshGpu(2, 2, 2, 2, 2, 6, 6, "floor_test")
        bubbleGpu = WaterGpuResourceManager.BubbleGpu(3, 3, 3, 48)
        readyStage = ReadyStage.GEOMETRY_READY
    }

    /**
     * R06-A §04.3: called on the GL thread from onSurfaceCreated — context + size-INDEPENDENT
     * resources only. No size-dependent FBO is created here; that is resize()'s job once the real
     * surface dimensions arrive. A new context generation always re-builds all resources.
     */
    fun init() {
        val t0 = System.nanoTime()
        contextGeneration++
        surfaceOutputGeneration = 0
        res.releaseAll()
        locCache.clear()
        uniformBindingErrors = mutableListOf()
        programHandles.clear()
        compileStatuses.clear()
        lastUniformValidationReport = null
        frozenInitFailure = null
        passOrder.clear()
        auditedPassPrograms.clear()
        auditedPassTextures.clear()
        auditedUnexpectedBindings.clear()
        auditedStaticResourceSampled = false
        staticResourceAuditStatus = StaticResourceAuditStatus.UNKNOWN
        readyStage = ReadyStage.NONE
        firstValidFrameDrawn = false
        firstFrameOutputVerified = false
        outputEvidenceLevel = OutputEvidenceLevel.NONE
        blockingInitError = false
        allProgramsLinked = false
        startupStall = null
        frameAttempts = 0
        surfaceWidth = 0
        surfaceHeight = 0
        lastSampledGlError = GLES30.GL_NO_ERROR

        val compileFn = programCompiler ?: { id, vs, fs -> res.compileProgramDetailed(id, vs, fs) }
        val contracts = ShaderUniformContract.allProgramContracts()
        contracts.forEach { c ->
            val st = compileFn(c.programId, c.vertexSrc, c.fragmentSrc)
            compileStatuses[c.programId] = st
            programHandles[c.programId] = st.programHandle
        }
        neutralProgram = programHandles[ShaderUniformContract.ShaderProgramId.NEUTRAL] ?: 0
        surfaceOpticsProgram = programHandles[ShaderUniformContract.ShaderProgramId.SURFACE_OPTICS] ?: 0
        causticsProgram = programHandles[ShaderUniformContract.ShaderProgramId.WORLD_CAUSTICS] ?: 0
        wireProgram = programHandles[ShaderUniformContract.ShaderProgramId.WIREFRAME] ?: 0
        volumetricProgram = programHandles[ShaderUniformContract.ShaderProgramId.VOLUMETRIC] ?: 0
        compositeProgram = programHandles[ShaderUniformContract.ShaderProgramId.COMPOSITE] ?: 0
        bubbleProgram = programHandles[ShaderUniformContract.ShaderProgramId.BUBBLES] ?: 0

        readyStage = ReadyStage.CONTEXT_READY
        val firstCompileFailure = compileStatuses.values.firstOrNull { !it.ok }
        if (firstCompileFailure != null) {
            blockingInitError = true
            val reason = if (firstCompileFailure.failedStage == "LINK") {
                "PROGRAM_LINK_FAILED: ${firstCompileFailure.programId.programName}"
            } else {
                "SHADER_COMPILE_FAILED: ${firstCompileFailure.programId.programName}/${firstCompileFailure.failedStage}"
            }
            failInit(
                reason = reason,
                failedProgram = firstCompileFailure.programId.programName,
                shaderStage = firstCompileFailure.failedStage,
            )
            res.releaseAll()
            return
        }
        allProgramsLinked = true
        // C02 §07.3 + R06-F P0-00: validate each linked program's REQUIRED_ACTIVE uniforms,
        // OPTIONAL_OPTIMIZED_OUT classification, type consistency, and GLSL contract via glGetActiveUniform.
        val contractOk = validateUniformContracts()
        if (!contractOk) {
            blockingInitError = true
            val report = lastUniformValidationReport
            failInit(
                reason = report?.failureReason ?: "REQUIRED_UNIFORM_BINDING_CONTRACT_FAILED",
                failedProgram = report?.failedProgram ?: "UNKNOWN",
                shaderStage = "UNIFORM_CONTRACT",
            )
            res.releaseAll()
            return
        }
        readyStage = ReadyStage.SHADERS_READY

        val customSetup = glContextSetupHook
        if (customSetup != null) {
            customSetup.invoke()
            readyStage = ReadyStage.GEOMETRY_READY
            initializedAtMs = (System.nanoTime() - t0) / 1_000_000L
            lastSampledGlError = glErrorProvider()
            readyStage = ReadyStage.WAITING_SURFACE_SIZE
            return
        }

        surfaceGpu = res.uploadMesh(scene.surface.buildMesh())
        floorGpu = res.uploadMesh(scene.floor.buildMesh())
        bubbleGpu = res.createBubbleRenderer()
        readyStage = ReadyStage.GEOMETRY_READY

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glClearColor(0.34f, 0.83f, 0.94f, 1f)
        cachedGpuCapabilities = res.gpuCapabilities() // B13: real glGetString on the GL thread
        // C04: extension advertised != callable. GpuTimer tries a real query; only on success do we
        // mark GPU timing available. Otherwise gpu_execution stays GPU_TIMING_UNAVAILABLE.
        val extAdvertised = cachedGpuCapabilities["timer_query_extension"] == true
        profiler.detectGpuTiming(extAdvertised, false)
        gpuTimer.onContextLost() // invalidate any query from the previous generation
        gpuTimer.initIfCapable(contextGeneration)
        if (gpuTimer.isCallable()) profiler.markGpuQueryCallable()
        initializedAtMs = (System.nanoTime() - t0) / 1_000_000L
        // R06-A/C: sample the REAL GL error at this diagnostic point, not a stale cache.
        lastSampledGlError = glErrorProvider()
        if (lastSampledGlError != GLES30.GL_NO_ERROR || res.lastError.isNotEmpty()) {
            uniformBindingErrors.add(res.lastError.ifEmpty { "GL error at init 0x${Integer.toHexString(lastSampledGlError)}" })
        }
        // R06-A: width/height not applied yet — wait for onSurfaceChanged with a real size.
        readyStage = ReadyStage.WAITING_SURFACE_SIZE
    }

    /**
     * R06-A §04.5 + R06-F P0-00: freeze the complete immutable init-failure snapshot BEFORE
     * setting readyStage = FAILED and BEFORE releasing GPU resources.
     */
    private fun failInit(
        reason: String,
        failedProgram: String = "NONE",
        shaderStage: String = "NONE",
    ) {
        val lastSuccessful = readyStage.name
        val sampledGlError = glErrorProvider()
        lastSampledGlError = sampledGlError
        val report = lastUniformValidationReport
        val compileStatusMap = compileStatuses.entries.associate { (id, st) ->
            id.programName to (st.vertexCompileStatus && st.fragmentCompileStatus)
        }
        val linkStatusMap = compileStatuses.entries.associate { (id, st) ->
            id.programName to st.programLinkStatus
        }
        val compileLogText = buildString {
            compileStatuses.values.forEach { st ->
                if (!st.vertexCompileStatus) appendLine("${st.programId.programName}/VERTEX: ${st.vertexCompileLog}")
                if (!st.fragmentCompileStatus) appendLine("${st.programId.programName}/FRAGMENT: ${st.fragmentCompileLog}")
            }
        }.trim().ifEmpty { res.shaderCompileLog }
        val linkLogText = buildString {
            compileStatuses.values.forEach { st ->
                if (!st.programLinkStatus && st.programLinkLog.isNotBlank()) {
                    appendLine("${st.programId.programName}/LINK: ${st.programLinkLog}")
                }
            }
        }.trim()

        frozenInitFailure = ShaderUniformContract.InitFailureRecord(
            failureReason = reason,
            lastSuccessfulStage = lastSuccessful,
            failedProgram = failedProgram,
            shaderStage = shaderStage,
            shaderCompileStatus = compileStatusMap,
            shaderCompileLog = compileLogText,
            programLinkStatus = linkStatusMap,
            programLinkLog = linkLogText,
            missingRequiredUniforms = report?.missingRequiredUniforms ?: emptyList(),
            optimizedOutUniforms = report?.optimizedOutUniforms ?: emptyList(),
            activeUniforms = report?.activeUniforms ?: emptyMap(),
            uniformTypeMismatches = report?.uniformTypeMismatches ?: emptyList(),
            contractMismatches = report?.contractMismatches ?: emptyList(),
            glError = sampledGlError,
            contextGeneration = contextGeneration,
            sourceSha = com.example.BuildConfig.SOURCE_COMMIT_SHA,
        )
        readyStage = ReadyStage.FAILED
        startupStall = StartupStall(
            lastStage = lastSuccessful,
            contextGeneration = contextGeneration,
            programCount = listOf(neutralProgram, surfaceOpticsProgram, causticsProgram, wireProgram,
                volumetricProgram, compositeProgram, bubbleProgram).count { it != 0 },
            surfaceWidth = surfaceWidth,
            surfaceHeight = surfaceHeight,
            fboComplete = depthFbo?.complete == true,
            frameAttempts = frameAttempts,
            executedPasses = passOrder.toList(),
            glError = lastSampledGlError,
            reason = reason,
            atNanos = System.nanoTime(),
        )
    }

    private fun setupVolumetricFbo(width: Int, height: Int) {
        res.deleteFbo(volumetricFbo)
        currentFbContract = FramebufferContract(width.coerceAtLeast(2), height.coerceAtLeast(2), volumetricScale)
        volumetricFbo = if (width > 1 && height > 1) {
            val fbo = testFboCreator?.invoke(currentFbContract.width, currentFbContract.height)
                ?: res.createDepthTextureFbo(currentFbContract.width, currentFbContract.height)
            fbo.takeIf { it.complete }
        } else null
    }

    /**
     * R06-F P0-01: Atomically clear surface output verification state on the GL thread when a
     * new surface output generation begins (e.g., runtime resize), ensuring Renderer and ViewModel
     * never hold split verification states.
     */
    fun invalidateSurfaceOutputVerification(newSurfaceGeneration: Int? = null) {
        if (newSurfaceGeneration != null && newSurfaceGeneration > 0) {
            surfaceOutputGeneration = newSurfaceGeneration
        }
        firstValidFrameDrawn = false
        firstFrameOutputVerified = false
        outputEvidenceLevel = OutputEvidenceLevel.NONE
        if (readyStage == ReadyStage.RELEASED || readyStage == ReadyStage.FAILED || readyStage == ReadyStage.NONE) {
            return
        }
        if (surfaceWidth <= 1 || surfaceHeight <= 1 || contextGeneration <= 0) {
            readyStage = ReadyStage.WAITING_SURFACE_SIZE
        } else if (canRender) {
            readyStage = ReadyStage.FRAMEBUFFERS_READY
        }
    }

    /**
     * R06-A §04.3 + R06-F P0-01: onSurfaceChanged applies the REAL width/height.
     * - Placeholder sizes (<= 1x1) cleanly hold in WAITING_SURFACE_SIZE without entering FAILED.
     * - Real size changes rebuild FBOs, update camera aspect, increment surfaceOutputGeneration, and
     *   atomically reset output verification via [invalidateSurfaceOutputVerification] so the state
     *   machine transitions cleanly back to RENDERER_READY.
     * - Duplicate same-size calls preserve the current readyStage & verification state intact.
     */
    fun resize(width: Int, height: Int) {
        if (readyStage == ReadyStage.RELEASED || contextGeneration <= 0) return
        if (!allProgramsLinked || surfaceGpu == null || floorGpu == null || bubbleGpu == null) return
        if (width <= 1 || height <= 1) {
            surfaceWidth = width
            surfaceHeight = height
            res.deleteFbo(depthFbo)
            depthFbo = null
            res.deleteFbo(volumetricFbo)
            volumetricFbo = null
            blockingInitError = false
            readyStage = ReadyStage.WAITING_SURFACE_SIZE
            invalidateSurfaceOutputVerification(null)
            return
        }
        val sizeChanged = width != surfaceWidth || height != surfaceHeight ||
            (evidenceFboEnabled && depthFbo?.complete != true)
        if (!sizeChanged && readyStage.ordinal >= ReadyStage.FRAMEBUFFERS_READY.ordinal &&
            readyStage != ReadyStage.FAILED
        ) {
            return
        }
        surfaceWidth = width
        surfaceHeight = height
        res.deleteFbo(depthFbo)
        depthFbo = if (evidenceFboEnabled) {
            val fbo = testFboCreator?.invoke(width, height) ?: res.createDepthTextureFbo(width, height)
            fbo.takeIf { it.complete }
        } else null
        setupVolumetricFbo(width, height)
        // Update real camera aspect at the actual surface size (projection matrix).
        scene.camera.setAspect(width.toFloat() / height.coerceAtLeast(1))

        lastSampledGlError = glErrorProvider()
        if ((evidenceFboEnabled && depthFbo?.complete != true) || lastSampledGlError != GLES30.GL_NO_ERROR) {
            blockingInitError = true
            failInit(
                reason = "SURFACE_FBO_INCOMPLETE_OR_GL_ERROR_${width}x${height}",
                failedProgram = "SURFACE_FBO",
                shaderStage = "FBO",
            )
            return
        }
        blockingInitError = false
        startupStall = null
        frozenInitFailure = null
        val nextSurfaceGen = if (surfaceOutputGeneration <= 0) 1 else surfaceOutputGeneration + 1
        invalidateSurfaceOutputVerification(nextSurfaceGen)
    }

    /** R06-F (F01): mark PixelCopy verification actively running on the submitted frame. */
    fun markOutputVerifying() {
        if (!firstFrameSubmitted || firstFrameOutputVerified) return
        if (readyStage == ReadyStage.FIRST_VALID_FRAME_SUBMITTED) {
            readyStage = ReadyStage.SURFACE_OUTPUT_VERIFYING
        }
    }

    /** R06-A: called by the host when a real display/present event is observable; never from draw. */
    fun markOutputVerified(level: OutputEvidenceLevel) {
        if (!firstFrameSubmitted) return
        if (level.ordinal > outputEvidenceLevel.ordinal) outputEvidenceLevel = level
        if (level.ordinal >= OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED.ordinal && !firstFrameOutputVerified) {
            firstFrameOutputVerified = true
            if (readyStage == ReadyStage.FIRST_VALID_FRAME_SUBMITTED ||
                readyStage == ReadyStage.SURFACE_OUTPUT_VERIFYING
            ) {
                readyStage = ReadyStage.FIRST_FRAME_OUTPUT_VERIFIED
            }
        }
    }

    fun render(timeSeconds: Float, width: Int, height: Int) {
        // R06-A (C01): canRender is derived from real conditions and does NOT require a frame to
        // have been submitted yet. This is the exact break of the old circular dependency.
        if (!canRender) return
        frameAttempts++
        passOrder.clear()
        auditedPassPrograms.clear()
        auditedPassTextures.clear()
        auditedUnexpectedBindings.clear()
        auditedStaticResourceSampled = false
        val cpuStart = System.nanoTime()

        // Real low-res FBO contract: recreate when scale changes (visible in P08 evidence).
        if (volumetricFbo == null || kotlin.math.abs(currentFbContract.scale - volumetricScale) > 0.01f) {
            setupVolumetricFbo(width, height)
        }

        // C06: quality evaluates EVERY frame. auto=false forces back to Q0 (which must fully respect
        // the user's parameters); auto=true drives real degradation from the honest renderer-loop p95.
        val p95 = profiler.currentPresentP95Ms()
        val budget = (WaterFrameProfiler.TARGETS["steady_present_p95_ms"] as Number).toFloat()
        val hasSamples = profiler.displayPresentP95Ms() != null || p95 > 0f
        if (autoQualityEnabled && hasSamples) {
            quality.evaluate(p95, budget, true, System.nanoTime())
        } else {
            // No valid sample -> never treat 0ms as "excellent"; also honor auto-disabled -> Q0.
            quality.evaluate(if (hasSamples) p95 else budget, budget, false, System.nanoTime())
        }
        val qp = quality.effectiveParams()

        // C06 "effective = user request capped by tier": when tier Q0 the user's values pass through
        // unchanged (fixes "auto off still overrides qp.volumetricSteps/detailNormal"). Higher tiers
        // only LOWER cost — never raise a user value.
        val userSteps = scene.volumetricSteps.coerceIn(2, 32)
        val userDetail = scene.detailNormalStrength.coerceIn(0f, 1f)
        val userBubbles = scene.bubbleDensity.toInt().coerceAtLeast(0)
        volumetricSteps = if (qp.useV1Fallback) 4 else minOf(userSteps, qp.volumetricSteps)
        effectiveDetailNormal = minOf(userDetail, qp.detailNormal)
        effectiveBubbleCount = minOf(userBubbles, qp.bubbleCount)
        effectiveQualityParams = mapOf(
            "tier" to quality.current.label,
            "user_volumetric_steps" to userSteps,
            "effective_volumetric_steps" to volumetricSteps,
            "user_detail_normal" to userDetail,
            "effective_detail_normal" to effectiveDetailNormal,
            "user_bubble_count" to userBubbles,
            "effective_bubble_count" to effectiveBubbleCount,
            "volume_fbo_scale" to qp.volumetricScale,
            "surface_grid" to qp.surfaceGrid,
            "floor_grid" to qp.floorGrid,
            "use_v1_fallback" to qp.useV1Fallback,
        )
        if (qp.useV1Fallback) requestV1Fallback = true // Q7: real safety degradation, surfaced to UI

        val updateStart = System.nanoTime()
        scene.updateScene(timeSeconds, width.toFloat() / height.coerceAtLeast(1))
        bubbles.update(timeSeconds, effectiveBubbleCount, 1.0f)
        profiler.onCpuUpdate((System.nanoTime() - updateStart) / 1_000_000f)
        passOrder.add("P01_SCENE_UPDATE")
        passOrder.add("P02_UNIFORMS")

        // ---- Scene pass into the real depth-texture FBO ----
        val sceneFbo = depthFbo?.takeIf { it.complete && it.depthTex != 0 }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneFbo?.framebuffer ?: 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)

        // Drain pre-draw GL errors so pass success reflects THIS pass's draw calls.
        while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* drain */ }

        val floorProgram = when {
            debugMode == DebugMode.CAUSTICS_ONLY -> causticsProgram
            opticsEnabled && debugMode !in DEBUG_2D && debugMode != DebugMode.OPTICS_ONLY -> causticsProgram
            else -> neutralProgram
        }
        val floorDrawStart = System.nanoTime()
        val floorDrawn = floorGpu?.let { mesh ->
            if (floorProgram != 0 && mesh.indexCount > 0) {
                drawFloor(mesh, floorProgram, timeSeconds, neutralBase = FLOOR_COLOR)
                glErrorProvider() == GLES30.GL_NO_ERROR
            } else false
        } ?: false
        profiler.onCpuSubmitPass((System.nanoTime() - floorDrawStart) / 1_000_000f)
        if (floorDrawn && sceneFbo != null) {
            passOrder.add("FLOOR_GEOMETRY")
            auditedPassPrograms["FLOOR_GEOMETRY"] = floorProgram
            auditedPassTextures["FLOOR_GEOMETRY"] = emptyList()
            if (floorProgram == causticsProgram && causticsProgram != 0) {
                passOrder.add("CAUSTICS")
                auditedPassPrograms["CAUSTICS"] = floorProgram
                auditedPassTextures["CAUSTICS"] = emptyList()
            }
        }

        val useOptics = opticsEnabled && debugMode !in (DEBUG_2D + DebugMode.CAUSTICS_ONLY + DebugMode.VOLUME_LIGHT_ONLY)
        val surfaceProgram = if (useOptics) surfaceOpticsProgram else neutralProgram
        val surfaceDrawStart = System.nanoTime()
        val surfaceDrawn = surfaceGpu?.let { mesh ->
            if (surfaceProgram != 0 && mesh.indexCount > 0) {
                drawSurface(mesh, surfaceProgram, timeSeconds, useOptics = useOptics, neutralBase = SURFACE_COLOR)
                glErrorProvider() == GLES30.GL_NO_ERROR
            } else false
        } ?: false
        profiler.onCpuSubmitPass((System.nanoTime() - surfaceDrawStart) / 1_000_000f)
        if (surfaceDrawn && sceneFbo != null) {
            passOrder.add("SURFACE_GEOMETRY")
            auditedPassPrograms["SURFACE_GEOMETRY"] = surfaceProgram
            auditedPassTextures["SURFACE_GEOMETRY"] = emptyList()
            if (useOptics && surfaceProgram == surfaceOpticsProgram) {
                passOrder.add("SURFACE_OPTICS")
                auditedPassPrograms["SURFACE_OPTICS"] = surfaceProgram
                auditedPassTextures["SURFACE_OPTICS"] = emptyList()
            }
        }

        if (sceneFbo != null && floorDrawn && surfaceDrawn) {
            passOrder.add("SCENE_DEPTH_FBO")
        }

        // ---- C07: transparent bubbles are drawn INTO the shared Scene FBO so they depth-test
        // against the REAL scene depth written by floor/surface (never against an empty default
        // framebuffer depth). This is the recommended "shared Scene Depth Final FBO" graph. ----
        if (bubblesEnabled && scene.bubblesEnabled &&
            debugMode !in (DEBUG_2D + DebugMode.CAUSTICS_ONLY + DebugMode.VOLUME_LIGHT_ONLY) &&
            sceneFbo != null
        ) {
            drawBubbles(timeSeconds, depthFbo?.framebuffer ?: 0)
        }

        // ---- Present the fully shaded scene color (now including correctly occluded bubbles) ----
        // R05-B04: blit the shaded scene color instead of re-drawing geometry a second time.
        // R06-F (F05): Present Blit is NEVER counted as water_body_scene_fbo or any 3D geometry layer.
        if (debugMode == DebugMode.VOLUME_LIGHT_ONLY) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, width, height)
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glClearColor(0.34f, 0.83f, 0.94f, 1f)
        } else if (sceneFbo != null) {
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, sceneFbo.framebuffer)
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0)
            GLES30.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_NEAREST)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            passOrder.add("PRESENT_BLIT")
        }

        // ---- Volumetric pass (real depth texture, single-scattering integral, depth-aware composite) ----
        if (volumetricEnabled && scene.volumetricEnabled &&
            debugMode !in (DEBUG_2D + DebugMode.CAUSTICS_ONLY + DebugMode.OPTICS_ONLY)
        ) {
            drawVolumetric(timeSeconds, width, height)
        }

        if (debugMode == DebugMode.WIREFRAME) drawWireframe(timeSeconds)
        if (debugMode == DebugMode.OPTICS_ONLY) passOrder.add("PASS_PREVIEW_OPTICS_ONLY")
        if (debugMode == DebugMode.CAUSTICS_ONLY) passOrder.add("PASS_PREVIEW_CAUSTICS_ONLY")
        if (debugMode == DebugMode.VOLUME_LIGHT_ONLY) passOrder.add("PASS_PREVIEW_VOLUME_LIGHT_ONLY")

        lastCpuSubmitMs = (System.nanoTime() - cpuStart) / 1_000_000f
        profiler.onCpuSubmitFrame(lastCpuSubmitMs)
        // R06-A: sample the REAL GL error at the end of the first frame (not a stale cache).
        lastSampledGlError = glErrorProvider()
        runFrameStaticResourceAudit()
        if (readyStage == ReadyStage.FRAMEBUFFERS_READY) {
            if (lastSampledGlError == GLES30.GL_NO_ERROR && passOrder.isNotEmpty()) {
                // DRAW_SUBMITTED: CPU commands submitted with a real pass list. Output verification
                // is a SEPARATE later step — never claim a presented/display frame here.
                readyStage = ReadyStage.FIRST_VALID_FRAME_SUBMITTED
                firstValidFrameDrawn = true
                if (outputEvidenceLevel == OutputEvidenceLevel.NONE) {
                    outputEvidenceLevel = OutputEvidenceLevel.DRAW_SUBMITTED
                }
            } else {
                blockingInitError = true
                failInit("FIRST_FRAME_GL_ERROR_OR_EMPTY_PASS_LIST")
            }
        }
    }

    /**
     * R06-F P0-03: real GL-thread runtime audit of executed shader programs, bound texture units,
     * and active GLSL samplers. Only analytic shaders and internal FBO attachments are permitted;
     * any unexpected external/Bitmap texture or missing pass marks the audit honestly.
     */
    private fun runFrameStaticResourceAudit() {
        val allowedDepthTex = depthFbo?.depthTex ?: 0
        val allowedVolColorTex = volumetricFbo?.colorTex ?: 0

        // 1. Audit bound textures on volumetric & composite passes.
        auditedPassTextures["VOLUMETRIC_LIGHT"]?.forEach { binding ->
            if (!binding.startsWith("GL_TEXTURE0:FBO_DEPTH($allowedDepthTex)") || allowedDepthTex <= 0) {
                auditedUnexpectedBindings.add("VOLUMETRIC_LIGHT:$binding")
            }
        }
        auditedPassTextures["DEPTH_AWARE_COMPOSITE"]?.forEach { binding ->
            val okVol = binding.startsWith("GL_TEXTURE0:FBO_VOL_COLOR($allowedVolColorTex)") && allowedVolColorTex > 0
            val okDepth = binding.startsWith("GL_TEXTURE1:FBO_DEPTH($allowedDepthTex)") && allowedDepthTex > 0
            if (!okVol && !okDepth) {
                auditedUnexpectedBindings.add("DEPTH_AWARE_COMPOSITE:$binding")
            }
        }
        // Analytic geometry/bubble passes must bind ZERO textures.
        for (pass in listOf("FLOOR_GEOMETRY", "CAUSTICS", "SURFACE_GEOMETRY", "SURFACE_OPTICS", "BUBBLES_3D")) {
            val bound = auditedPassTextures[pass].orEmpty()
            if (bound.isNotEmpty()) {
                auditedUnexpectedBindings.add("$pass:${bound.joinToString(",")}")
            }
        }
        // 2. Audit active sampler2D uniforms across linked programs.
        val report = lastUniformValidationReport
        report?.activeUniforms?.forEach { (progName, uniforms) ->
            uniforms.forEach { u ->
                val isSampler = u.glType == GLES30.GL_SAMPLER_2D ||
                    ShaderUniformContract.UniformGlType.describeGlType(u.glType).contains("sampler", ignoreCase = true)
                if (isSampler) {
                    val baseName = u.name.substringBefore("[").trim()
                    val key = "$progName/$baseName"
                    if (key !in ALLOWED_INTERNAL_FBO_SAMPLERS) {
                        auditedUnexpectedBindings.add("UNEXPECTED_SAMPLER:$key")
                    }
                }
            }
        }
        // 3. Record any injected external/bitmap texture bindings (test verification hook).
        if (testUnexpectedStaticTextures.isNotEmpty()) {
            auditedUnexpectedBindings.addAll(testUnexpectedStaticTextures)
        }

        auditedStaticResourceSampled = auditedUnexpectedBindings.isNotEmpty()
        val hasAll6Canonical = CANONICAL_6_PASSES.all { passOrder.contains(it) }
        staticResourceAuditStatus = when {
            auditedStaticResourceSampled -> StaticResourceAuditStatus.STATIC_RESOURCE_SAMPLED
            hasAll6Canonical &&
                lastSampledGlError == GLES30.GL_NO_ERROR &&
                report?.valid != false -> StaticResourceAuditStatus.AUDIT_COMPLETE_NO_STATIC
            else -> StaticResourceAuditStatus.AUDIT_INCOMPLETE
        }
    }

    /**
     * R06-A §04.4: called by the host after an OBSERVABLE present event (e.g. PixelCopy/surface
     * capture) — NEVER from inside onDrawFrame. Advancing to RENDERER_READY still requires an
     * output-verified level, so a mere eglSwapBuffers success cannot fake physical presentation.
     */
    fun markPresented() {
        if (readyStage == ReadyStage.FIRST_FRAME_OUTPUT_VERIFIED ||
            outputEvidenceLevel.ordinal >= OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED.ordinal
        ) {
            if (readyStage == ReadyStage.FIRST_FRAME_OUTPUT_VERIFIED) readyStage = ReadyStage.FIRST_FRAME_PRESENTED
            if (readyStage == ReadyStage.FIRST_FRAME_PRESENTED) readyStage = ReadyStage.RENDERER_READY
        }
    }

    /** R06-A §04.5: watchdog probe; if startup stalls, freeze an immutable diagnostic snapshot. */
    fun checkStartupWatchdog(timeoutMs: Long) {
        if (readyStage == ReadyStage.RENDERER_READY || firstFrameOutputVerified) return
        if (startupStall != null) return
        // Only meaningful once init has had a chance to run (CONTEXT_READY or later).
        if (readyStage == ReadyStage.NONE) return
        val now = System.nanoTime()
        val stalledAt = if (initializedAtMs > 0) initializedAtMs else 0L
        // The watchdog is driven by the host with an elapsed wall-clock budget; when it fires we
        // record the last known stage and current resource status.
        if (elapsedSinceWatchdogStartMs(now) >= timeoutMs) {
            blockingInitError = true
            failInit(
                reason = "STARTUP_WATCHDOG_TIMEOUT lastStage=${readyStage.name} initMs=$stalledAt",
                failedProgram = "WATCHDOG",
                shaderStage = readyStage.name,
            )
        }
    }

    private var watchdogStartNanos: Long = System.nanoTime()
    fun armWatchdog() { watchdogStartNanos = System.nanoTime() }
    private fun elapsedSinceWatchdogStartMs(now: Long): Long = (now - watchdogStartNanos) / 1_000_000L

    // B08: effective params applied from quality controller without mutating the user's scene values.
    private var volumetricSteps: Int = 8
    private var effectiveDetailNormal: Float = 0.55f
    private var effectiveBubbleCount: Int = 40

    /** C06: actual effective parameters applied this frame (user request capped by tier). */
    @Volatile var effectiveQualityParams: Map<String, Any> = emptyMap()
        private set
    /** C06 Q7: set when the real quality tier requests safety degradation to V1. */
    @Volatile var requestV1Fallback: Boolean = false
        private set
    /** C06: consumed by the host after reading, so a one-shot fallback is not repeated. */
    fun consumeV1FallbackRequest(): Boolean {
        val v = requestV1Fallback
        requestV1Fallback = false
        return v
    }

    private val DEBUG_2D = setOf(DebugMode.DEPTH, DebugMode.NORMAL, DebugMode.WIREFRAME)

    // ---- C02 §07.3 + R06-F P0-00: per-program uniform binding contract ----
    private data class UniformContract(val programContract: ShaderUniformContract.ProgramContract)

    private val contractByProgramId: Map<ShaderUniformContract.ShaderProgramId, UniformContract> =
        ShaderUniformContract.allProgramContracts().associate { it.programId to UniformContract(it) }

    /**
     * R06-F P0-00: validate all 7 linked programs using glGetProgramiv / glGetActiveUniform /
     * glGetUniformLocation via [ShaderUniformContract.validateContracts].
     * REQUIRED_ACTIVE missing/wrong-type -> blocks init; OPTIONAL_OPTIMIZED_OUT (-1) -> allowed.
     */
    private fun validateUniformContracts(): Boolean {
        val handles = ShaderUniformContract.ShaderProgramId.entries.associateWith { id ->
            when (id) {
                ShaderUniformContract.ShaderProgramId.NEUTRAL -> neutralProgram
                ShaderUniformContract.ShaderProgramId.SURFACE_OPTICS -> surfaceOpticsProgram
                ShaderUniformContract.ShaderProgramId.WORLD_CAUSTICS -> causticsProgram
                ShaderUniformContract.ShaderProgramId.WIREFRAME -> wireProgram
                ShaderUniformContract.ShaderProgramId.VOLUMETRIC -> volumetricProgram
                ShaderUniformContract.ShaderProgramId.COMPOSITE -> compositeProgram
                ShaderUniformContract.ShaderProgramId.BUBBLES -> bubbleProgram
            }
        }
        val report = ShaderUniformContract.validateContracts(
            programHandles = handles,
            contracts = ShaderUniformContract.allProgramContracts(),
            introspector = uniformIntrospector,
        )
        lastUniformValidationReport = report
        uniformBindingErrors.clear()
        uniformBindingErrors.addAll(report.allErrors)
        return report.valid
    }

    // ---- Uniform helpers (R05-B02: validation + correct counts) ----
    private fun loc(program: Int, name: String): Int = locCache.getOrPut(program to name) {
        val l = GLES30.glGetUniformLocation(program, name)
        if (l < 0 && !knownOptional(program, name)) uniformBindingErrors.add("uniform '$name' not found (not in optional contract)")
        l
    }

    private fun knownOptional(program: Int, name: String): Boolean {
        val progId = programHandles.entries.firstOrNull { it.value == program }?.key ?: return false
        return contractByProgramId[progId]?.programContract?.isKnownOptional(name) == true
    }

    private fun u3f(program: Int, name: String, v: FloatArray) {
        val l = loc(program, name)
        if (l >= 0) GLES30.glUniform3f(l, v[0], v[1], v[2])
    }
    private fun u3fv(program: Int, name: String, v: FloatArray) {
        val l = loc(program, name)
        // count MUST be 1 for a single vec3 uniform (B02).
        if (l >= 0) GLES30.glUniform3fv(l, 1, v, 0)
    }
    private fun uMat4(program: Int, name: String, v: FloatArray) {
        val l = loc(program, name)
        if (l >= 0) GLES30.glUniformMatrix4fv(l, 1, false, v, 0)
    }

    /**
     * Shared wave field uniforms (R05-B05 / R06-B C02): ONE source of truth on all wave-consuming
     * programs. CRITICAL (C02 §07.2): the GPU vertex shader's Gerstner displacement reads the vec4
     * `uWaveMeta` (x=speedScale, y=time, z=seedPhase, w=baseHeight). The old code only uploaded three
     * separate scalars, so uWaveMeta stayed (0,0,0,0) and the surface collapsed to a flat y=0 plane
     * with frozen time. We now upload the full vec4 plus the scalar aliases used by the fragment
     * shaders (caustics/volumetric), keeping CPU and GPU on the identical wave vocabulary.
     */
    private fun bindWaveField(program: Int, timeSeconds: Float) {
        for (i in 0..3) {
            val wv = scene.waveVec4(i)
            val l = loc(program, "uWaveDir$i")
            if (l >= 0) GLES30.glUniform4f(l, wv[0], wv[1], wv[2], wv[3])
        }
        // C02: full uWaveMeta vec4 — the actual uniform consumed by GERSTNER_GLSL.
        val wm = loc(program, "uWaveMeta")
        if (wm >= 0) GLES30.glUniform4f(wm, scene.waveSpeedScale, timeSeconds, scene.waveSeedPhase, scene.waveBaseY)
        // Scalar aliases consumed by caustics/volumetric fragment wave-field functions.
        val ss = loc(program, "uWaveSpeedScale"); if (ss >= 0) GLES30.glUniform1f(ss, scene.waveSpeedScale)
        val sp = loc(program, "uWaveSeedPhase"); if (sp >= 0) GLES30.glUniform1f(sp, scene.waveSeedPhase)
        val by = loc(program, "uWaveBaseY"); if (by >= 0) GLES30.glUniform1f(by, scene.waveBaseY)
    }

    private fun commonUniforms(program: Int, timeSeconds: Float) {
        uMat4(program, "uViewProj", scene.camera.viewProjectionArray())
        val tl = loc(program, "uTime"); if (tl >= 0) GLES30.glUniform1f(tl, timeSeconds)
        // B01: uDeform is NO LONGER set unconditionally — each draw path sets it explicitly.
        val dl = loc(program, "uDebugMode"); if (dl >= 0) GLES30.glUniform1i(dl, effectiveDebugCode())
        val nl = loc(program, "uNear"); if (nl >= 0) GLES30.glUniform1f(nl, scene.camera.config.near)
        val fl = loc(program, "uFar"); if (fl >= 0) GLES30.glUniform1f(fl, scene.camera.config.far)
        // B01/B05/C02: surface geometry/waves come from the scene, never a hardcoded 4.0 in the shader.
        bindWaveField(program, timeSeconds)
    }

    private fun neutralUniforms(program: Int, timeSeconds: Float, base: FloatArray, deform: Int) {
        commonUniforms(program, timeSeconds)
        val dl = loc(program, "uDeform"); if (dl >= 0) GLES30.glUniform1i(dl, deform)
        u3f(program, "uBaseColor", base)
        uMat4(program, "uModel", IDENTITY)
    }

    private fun drawFloor(m: WaterGpuResourceManager.MeshGpu, program: Int, t: Float, neutralBase: FloatArray) {
        GLES30.glUseProgram(program)
        if (program == causticsProgram) {
            bindCausticsUniforms(t)
        } else {
            neutralUniforms(program, t, neutralBase, deform = 0)
        }
        // B01: floor keeps its REAL terrain height — uDeform=0 and identity model (VBO holds world positions).
        GLES30.glBindVertexArray(m.vao)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, m.indexCount, GLES30.GL_UNSIGNED_INT, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun drawSurface(m: WaterGpuResourceManager.MeshGpu, program: Int, t: Float, useOptics: Boolean, neutralBase: FloatArray) {
        GLES30.glUseProgram(program)
        if (useOptics) bindSurfaceOpticsUniforms(t) else neutralUniforms(program, t, neutralBase, deform = 1)
        // B01: surface uses Gerstner displacement — uDeform=1 set in its binding path.
        GLES30.glBindVertexArray(m.vao)
        GLES30.glDrawElements(GLES30.GL_TRIANGLES, m.indexCount, GLES30.GL_UNSIGNED_INT, 0)
        GLES30.glBindVertexArray(0)
    }

    private fun bindCausticsUniforms(t: Float) {
        val p = causticsProgram
        commonUniforms(p, t)
        val dl = loc(p, "uDeform"); if (dl >= 0) GLES30.glUniform1i(dl, 0) // floor geometry, no surface deform
        // C02 §07.1: the static floor vertex shader consumes uModel * vec4(aPosition,1). Without a
        // bound uModel it defaults to all-zero and the entire floor collapses into a point (the
        // exact world-space caustics path — not only neutral — must upload a valid model matrix).
        uMat4(p, "uModel", IDENTITY) // floor VBO already holds world positions -> identity
        val csl = loc(p, "uCausticsStrength"); if (csl >= 0) GLES30.glUniform1f(csl, scene.causticsStrength)
        val cfl = loc(p, "uCausticsFrequency"); if (cfl >= 0) GLES30.glUniform1f(cfl, scene.causticsFrequency)
        u3f(p, "uLightDir", floatArrayOf(scene.lightDirection.x, scene.lightDirection.y, scene.lightDirection.z))
        u3f(p, "uWaterTint", scene.waterTint)
        u3fv(p, "uSigmaA", scene.medium.sigmaA)
        u3fv(p, "uSigmaS", scene.medium.sigmaS)
        val cl = loc(p, "uClarity"); if (cl >= 0) GLES30.glUniform1f(cl, scene.medium.clarity)
    }

    private fun bindSurfaceOpticsUniforms(t: Float) {
        val p = surfaceOpticsProgram
        commonUniforms(p, t)
        uMat4(p, "uModel", IDENTITY) // C02: valid model matrix even though Gerstner path ignores it
        val dl = loc(p, "uDeform"); if (dl >= 0) GLES30.glUniform1i(dl, 1) // surface Gerstner
        u3f(p, "uCameraPos", floatArrayOf(scene.camera.eyePosition.x, scene.camera.eyePosition.y, scene.camera.eyePosition.z))
        u3f(p, "uLightDir", floatArrayOf(scene.lightDirection.x, scene.lightDirection.y, scene.lightDirection.z))
        u3f(p, "uLightColor", scene.lightColor)
        set1f(p, "uLightIntensity", scene.lightIntensity)
        set1f(p, "uDetailNormal", effectiveDetailNormal)
        set1f(p, "uFresnelStrength", scene.fresnelStrength)
        set1f(p, "uRefractionStrength", scene.refractionStrength)
        set1f(p, "uSpecularStrength", scene.specularStrength)
        u3fv(p, "uSigmaA", scene.medium.sigmaA)
        u3fv(p, "uSigmaS", scene.medium.sigmaS)
        set1f(p, "uClarity", scene.medium.clarity)
        u3f(p, "uWaterTint", scene.waterTint)
    }

    private fun set1f(program: Int, name: String, value: Float) {
        val l = loc(program, name); if (l >= 0) GLES30.glUniform1f(l, value)
    }
    private fun set1i(program: Int, name: String, value: Int) {
        val l = loc(program, name); if (l >= 0) GLES30.glUniform1i(l, value)
    }

    /** Volumetric ray march into a REAL low-res depth-texture FBO, then depth-aware composite. */
    private fun drawVolumetric(t: Float, width: Int, height: Int) {
        val vf = volumetricFbo?.takeIf { it.complete && it.colorTex != 0 } ?: return
        val sceneDepth = depthFbo?.takeIf { it.complete && it.depthTex != 0 }?.depthTex ?: return // B03: real depth texture, never color proxy
        val p = volumetricProgram
        val compProg = compositeProgram
        if (p == 0 || compProg == 0) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, vf.framebuffer)
        GLES30.glViewport(0, 0, vf.width, vf.height)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(p)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneDepth)
        set1i(p, "uSceneDepth", 0)
        uMat4(p, "uInvViewProj", scene.camera.inverseViewProjectionArray())
        u3f(p, "uCameraPos", floatArrayOf(scene.camera.eyePosition.x, scene.camera.eyePosition.y, scene.camera.eyePosition.z))
        u3f(p, "uLightDir", floatArrayOf(scene.lightDirection.x, scene.lightDirection.y, scene.lightDirection.z))
        u3f(p, "uLightColor", scene.lightColor)
        set1f(p, "uTime", t)
        set1i(p, "uSteps", volumetricSteps)
        u3fv(p, "uSigmaA", scene.medium.sigmaA)
        u3fv(p, "uSigmaS", scene.medium.sigmaS)
        set1f(p, "uNear", scene.camera.config.near)
        set1f(p, "uFar", scene.camera.config.far)
        set1f(p, "uFloorBaseY", scene.floor.baseHeight) // C08 §10.1 water-slab bottom
        bindWaveField(p, t)
        // C04: the old `val gpuStart = System.nanoTime(); onGpuPass(now - gpuStart)` recorded CPU
        // submission time as GPU time — removed. Only a real EXT_disjoint_timer_query result via
        // profiler.gpuTimer may call onGpuPass; otherwise gpu_pass stays GPU_TIMING_UNAVAILABLE.
        gpuTimer.beginIfAvailable()
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        gpuTimer.endIfAvailable()
        gpuTimer.pollInto(profiler)
        val volOk = glErrorProvider() == GLES30.GL_NO_ERROR
        if (volOk) {
            passOrder.add("VOLUMETRIC_LIGHT")
            auditedPassPrograms["VOLUMETRIC_LIGHT"] = p
            auditedPassTextures["VOLUMETRIC_LIGHT"] = listOf("GL_TEXTURE0:FBO_DEPTH($sceneDepth)")
        }

        // Pass B: depth-aware composite (real full-res depth guides the upsample weights).
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        compositeAdditive(vf.colorTex, scene.volumetricStrength, sceneDepth)
        val compOk = glErrorProvider() == GLES30.GL_NO_ERROR
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        if (volOk && compOk) {
            passOrder.add("DEPTH_AWARE_COMPOSITE")
            auditedPassPrograms["DEPTH_AWARE_COMPOSITE"] = compProg
            auditedPassTextures["DEPTH_AWARE_COMPOSITE"] = listOf(
                "GL_TEXTURE0:FBO_VOL_COLOR(${vf.colorTex})",
                "GL_TEXTURE1:FBO_DEPTH($sceneDepth)",
            )
        }
    }

    /** Additive depth-aware composite: low-res scatter upsampled with full-res depth-edge weights. */
    private fun compositeAdditive(tex: Int, intensity: Float, sceneDepth: Int) {
        val p = compositeProgram
        if (p == 0 || tex == 0 || sceneDepth == 0) return
        GLES30.glUseProgram(p)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        val tl = loc(p, "uTexture"); if (tl >= 0) GLES30.glUniform1i(tl, 0)
        set1f(p, "uIntensity", intensity) // applied ONCE here (B04: no double multiply)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneDepth)
        val dl = loc(p, "uSceneDepth"); if (dl >= 0) GLES30.glUniform1i(dl, 1)
        // C08 §10.3: independent texel size in both axes from the LOW-RES volume FBO.
        val ts = loc(p, "uTexelSize")
        if (ts >= 0) GLES30.glUniform2f(ts,
            1f / currentFbContract.width.coerceAtLeast(1),
            1f / currentFbContract.height.coerceAtLeast(1))
        set1f(p, "uNear", scene.camera.config.near)
        set1f(p, "uFar", scene.camera.config.far)
        GLES30.glBindVertexArray(0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    /**
     * C07: draw instanced bubbles into [targetFbo] (the Scene FBO carrying the REAL depth texture).
     * GL_DEPTH_TEST stays ON and depthMask is OFF — bubbles behind floor/surface are genuinely
     * occluded by scene depth. Transparent bubbles never write depth, so subsequent volume light
     * integration (which reads scene depth) is not corrupted by them. No color proxy, no re-render.
     */
    private fun drawBubbles(t: Float, targetFbo: Int) {
        val bg = bubbleGpu ?: return
        val p = bubbleProgram
        if (p == 0 || targetFbo == 0) return
        val data = bubbles.instanceData(scene.camera)
        if (data.isEmpty()) return
        res.updateBubbleInstances(bg, data)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, targetFbo)
        GLES30.glViewport(0, 0, surfaceWidth, surfaceHeight)
        GLES30.glUseProgram(p)
        uMat4(p, "uViewProj", scene.camera.viewProjectionArray())
        val v = scene.camera.view.data
        u3f(p, "uCameraRight", floatArrayOf(v[0], v[4], v[8]))
        u3f(p, "uCameraUp", floatArrayOf(v[1], v[5], v[9]))
        u3f(p, "uLightDir", floatArrayOf(scene.lightDirection.x, scene.lightDirection.y, scene.lightDirection.z))
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)   // C07: real scene-depth occlusion
        GLES30.glDepthFunc(GLES30.GL_LESS)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)               // transparent: read depth but do not write it
        GLES30.glBindVertexArray(bg.quadVao)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, data.size / 5)
        GLES30.glBindVertexArray(0)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
        if (glErrorProvider() == GLES30.GL_NO_ERROR) {
            passOrder.add("BUBBLES_3D")
            auditedPassPrograms["BUBBLES_3D"] = p
            auditedPassTextures["BUBBLES_3D"] = emptyList()
        }
    }

    private fun effectiveDebugCode(): Int = when (debugMode) {
        DebugMode.DEPTH -> 1
        DebugMode.NORMAL -> 2
        else -> 0
    }

    /**
     * R05-B10 + R06-B C02 §07.4: use the dedicated wireframe VAOs, and show the SAME geometry as the
     * production renderer — surface wireframe follows the real Gerstner wave (uDeform=1), floor
     * wireframe follows the real static terrain (uDeform=0). Both bind a valid uModel so the debug
     * view never displays a fake flat/different world. uWaveMeta is bound with real time (C02).
     */
    private fun drawWireframe(t: Float) {
        GLES30.glUseProgram(wireProgram)
        uMat4(wireProgram, "uViewProj", scene.camera.viewProjectionArray())
        set1f(wireProgram, "uTime", t)
        set1i(wireProgram, "uDebugMode", 3)
        bindWaveField(wireProgram, t)
        uMat4(wireProgram, "uModel", IDENTITY) // valid model matrix for both meshes (VBO holds world/base pos)
        val dl = loc(wireProgram, "uDeform")
        surfaceGpu?.let { m ->
            if (dl >= 0) GLES30.glUniform1i(dl, 1) // surface: real dynamic Gerstner geometry
            GLES30.glBindVertexArray(m.wireVao)
            GLES30.glDrawElements(GLES30.GL_LINES, m.edgeIndexCount, GLES30.GL_UNSIGNED_INT, 0)
        }
        floorGpu?.let { m ->
            if (dl >= 0) GLES30.glUniform1i(dl, 0) // floor: real static terrain geometry
            GLES30.glBindVertexArray(m.wireVao)
            GLES30.glDrawElements(GLES30.GL_LINES, m.edgeIndexCount, GLES30.GL_UNSIGNED_INT, 0)
        }
        GLES30.glBindVertexArray(0)
        passOrder.add("DEBUG_WIREFRAME_LINES")
    }

    /** Immutable diagnostic snapshot for cross-thread evidence (R05-B09). */
    data class DiagnosticSnapshot(
        val generation: Int,
        val readyStage: String,
        val canRender: Boolean,
        val firstFrameSubmitted: Boolean,
        val firstFrameOutputVerified: Boolean,
        val rendererReady: Boolean,
        val outputEvidenceLevel: String,
        val surfaceWidth: Int,
        val surfaceHeight: Int,
        val frameAttempts: Int,
        val startupStall: StartupStall?,
        val passOrder: List<String>,
        val gpuObjects: Map<String, Int>,
        val shaderLog: String,
        val glError: Int,
        val uniformBindingErrors: List<String>,
        val opticalParameters: Map<String, Any>,
        val qualityLevel: String,
        val profiler: Map<String, Any>,
        val gpuCapabilities: Map<String, Any>,
        val actualRendererPath: String,
        val initFailure: ShaderUniformContract.InitFailureRecord? = null,
        val optimizedOutUniforms: List<String> = emptyList(),
        val programCompileDetails: Map<String, Any> = emptyMap(),
        val surfaceOutputGeneration: Int = 0,
        val staticResourceAuditStatus: String = StaticResourceAuditStatus.UNKNOWN.name,
    )

    fun diagnosticSnapshot(): DiagnosticSnapshot {
        val compileMap = LinkedHashMap<String, Any>()
        compileStatuses.forEach { (id, st) ->
            compileMap[id.programName] = mapOf(
                "program_handle" to st.programHandle,
                "vertex_compile_status" to st.vertexCompileStatus,
                "vertex_compile_log" to st.vertexCompileLog,
                "fragment_compile_status" to st.fragmentCompileStatus,
                "fragment_compile_log" to st.fragmentCompileLog,
                "program_link_status" to st.programLinkStatus,
                "program_link_log" to st.programLinkLog,
                "failed_stage" to st.failedStage,
                "gl_error" to st.glError,
            )
        }
        return DiagnosticSnapshot(
            generation = contextGeneration,
            readyStage = readyStage.name,
            canRender = canRender,
            firstFrameSubmitted = firstFrameSubmitted,
            firstFrameOutputVerified = firstFrameOutputVerified,
            rendererReady = rendererReady,
            outputEvidenceLevel = outputEvidenceLevel.name,
            surfaceWidth = surfaceWidth,
            surfaceHeight = surfaceHeight,
            frameAttempts = frameAttempts,
            startupStall = startupStall,
            passOrder = passOrder.toList(),
            gpuObjects = res.liveObjectCounts(),
            shaderLog = frozenInitFailure?.shaderCompileLog?.ifEmpty { res.shaderCompileLog }?.ifEmpty { "OK" }
                ?: res.shaderCompileLog.ifEmpty { "OK" },
            glError = lastSampledGlError,
            uniformBindingErrors = uniformBindingErrors.toList(),
            opticalParameters = scene.opticalConfig(),
            qualityLevel = quality.current.label,
            profiler = profiler.snapshot(),
            gpuCapabilities = cachedGpuCapabilities,
            actualRendererPath = when {
                readyStage == ReadyStage.FAILED -> "TAB03_V2_FAILED"
                firstFrameSubmitted -> "TAB03_V2_GLES3"
                else -> "TAB03_V2_INITIALIZING"
            },
            initFailure = frozenInitFailure,
            optimizedOutUniforms = lastUniformValidationReport?.optimizedOutUniforms ?: emptyList(),
            programCompileDetails = compileMap,
            surfaceOutputGeneration = surfaceOutputGeneration,
            staticResourceAuditStatus = staticResourceAuditStatus.name,
        )
    }

    /**
     * R06-E §05/§07 & R06-F (F05 + P0-03): honest, GL-thread-derived report of which real 3D
     * layers and texture bindings this frame actually executed. Derived strictly from [passOrder]
     * and the GL-thread static resource audit — never a fixed boolean literal.
     */
    fun independentLayerReport(): Map<String, Any> {
        val p = passOrder.toList()
        val hasExact = { tag: String -> p.contains(tag) }
        val surface = hasExact("SURFACE_GEOMETRY")
        val floor = hasExact("FLOOR_GEOMETRY")
        val caustics = hasExact("CAUSTICS")
        val sceneFbo = hasExact("SCENE_DEPTH_FBO") && surface && floor
        val bubbles3d = hasExact("BUBBLES_3D")
        val volumetric = hasExact("VOLUMETRIC_LIGHT")
        val composite = hasExact("DEPTH_AWARE_COMPOSITE")
        val staticSampled = auditedStaticResourceSampled || auditedUnexpectedBindings.isNotEmpty()
        return mapOf(
            "surface_layer" to surface,
            "floor_layer" to floor,
            "caustics_layer" to caustics,
            "floor_world_caustics_layer" to (floor && caustics),
            "water_body_scene_fbo" to sceneFbo,
            "bubbles_3d_layer" to bubbles3d,
            "volumetric_light_layer" to volumetric,
            "depth_aware_composite" to composite,
            "SURFACE_GEOMETRY" to surface,
            "FLOOR_GEOMETRY" to floor,
            "CAUSTICS" to caustics,
            "BUBBLES_3D" to bubbles3d,
            "VOLUMETRIC_LIGHT" to volumetric,
            "DEPTH_AWARE_COMPOSITE" to composite,
            "static_plate_sampled" to staticSampled,
            "audit_status" to staticResourceAuditStatus.name,
            "audited_programs" to auditedPassPrograms.toMap(),
            "audited_textures_by_pass" to auditedPassTextures.toMap(),
            "unexpected_texture_bindings" to auditedUnexpectedBindings.toList(),
            "basis" to "executed_pass_list_GL_thread",
            "executed_passes" to p,
        )
    }

    /**
     * R06-E §04 + R06-F P0-03: texture/material sources derived from the GL-thread sampler and
     * bound-texture audit rather than hardcoded static strings.
     */
    fun textureSourceReport(): Map<String, Any> {
        val staticSampled = auditedStaticResourceSampled || auditedUnexpectedBindings.isNotEmpty()
        val staticBgStatus = when {
            staticSampled -> "STATIC_RESOURCE_SAMPLED"
            staticResourceAuditStatus == StaticResourceAuditStatus.AUDIT_INCOMPLETE -> "AUDIT_INCOMPLETE"
            else -> "NOT_SAMPLED"
        }
        return mapOf(
            "material_texture" to "PROCEDURAL_GERSTNER_ANALYTIC",
            "normal_texture" to "ANALYTIC_DERIVATIVE_DETAIL_NORMAL_uDetailNormal",
            "optical_lut" to "ANALYTIC_FRESNEL_SNELL_TIR_NO_LUT_TEXTURE",
            "scene_depth" to "REAL_DEPTH_COMPONENT24_RENDER_TARGET",
            "static_background_image" to staticBgStatus,
            "audit_status" to staticResourceAuditStatus.name,
            "audit_basis" to "gl_thread_program_sampler_and_texture_binding_audit",
            "audited_programs" to auditedPassPrograms.toMap(),
            "audited_textures_by_pass" to auditedPassTextures.toMap(),
            "unexpected_texture_bindings" to auditedUnexpectedBindings.toList(),
            "acts_on_3d_geometry" to true,
            "note" to "Derived from live GL-thread program/sampler/texture audit; analytic functions of 3D geometry only.",
        )
    }

    fun meshStatistics(): Map<String, Any> = mapOf(
        "surface" to scene.surface.buildMesh().statistics(),
        "floor" to scene.floor.buildMesh().statistics(),
        "gpu_objects" to res.liveObjectCounts(),
        "shader_compile_log" to res.shaderCompileLog.ifEmpty { "OK" },
        "gl_error" to res.lastGlError(),
        "uniform_binding_errors" to uniformBindingErrors.toList(),
        "optical_parameters" to scene.opticalConfig(),
        "executed_passes" to passOrder.toList(),
        "context_generation" to contextGeneration,
        "surface_output_generation" to surfaceOutputGeneration,
        "static_resource_audit_status" to staticResourceAuditStatus.name,
        "ready_stage" to readyStage.name,
        "can_render" to canRender,
        "first_frame_submitted" to firstFrameSubmitted,
        "first_frame_output_verified" to firstFrameOutputVerified,
        "output_evidence_level" to outputEvidenceLevel.name,
        "surface_size" to "${surfaceWidth}x${surfaceHeight}",
        "frame_attempts" to frameAttempts,
        "startup_stall" to (startupStall?.let {
            mapOf("last_stage" to it.lastStage, "reason" to it.reason, "frame_attempts" to it.frameAttempts,
                "executed_passes" to it.executedPasses, "gl_error" to it.glError)
        } ?: "NONE"),
        "scene_fbo" to (depthFbo?.let { "RGBA8 + DEPTH_COMPONENT24 texture (${it.width}x${it.height}) complete=${it.complete}" } ?: "NONE"),
    )

    /** GL-thread-only: invalidate all handles; caller must queue this onto the GL thread.
     *  Preserves [frozenInitFailure] and [startupStall] so post-release failure Evidence exports intact. */
    fun release() {
        readyStage = ReadyStage.RELEASED
        firstValidFrameDrawn = false
        firstFrameOutputVerified = false
        outputEvidenceLevel = OutputEvidenceLevel.NONE
        allProgramsLinked = false
        blockingInitError = false
        staticResourceAuditStatus = StaticResourceAuditStatus.UNKNOWN
        auditedPassPrograms.clear()
        auditedPassTextures.clear()
        auditedUnexpectedBindings.clear()
        auditedStaticResourceSampled = false
        gpuTimer.close()
        res.releaseAll()
        locCache.clear()
        programHandles.clear()
    }

    /** R06-A §04.5: safe degrade path used by the watchdog/GL-error handler. */
    fun degradeToFailed(reason: String) {
        blockingInitError = true
        failInit(reason)
    }

    /**
     * R06-C (C09): apply a real seed on the GL thread — waves/phase (via scene.reseed), bubbles
     * distribution, and reset the performance window. Called only when seedEpoch actually changes.
     */
    fun applyReseed(epoch: Int) {
        scene.reseed(epoch)
        bubbles.reseed(scene.sceneSeed, effectiveBubbleCount.coerceAtLeast(1))
        profiler.resetWindow()
    }

    /** R06-C (C09): full Reset — scene defaults, bubbles, quality, debug, perf window; NO EGL rebuild. */
    fun applyReset() {
        scene.resetToDefaults()
        bubbles.reset(scene.bubbleDensity.toInt().coerceAtLeast(1))
        quality.reset()
        autoQualityEnabled = false
        debugMode = DebugMode.NEUTRAL
        volumetricEnabled = true
        bubblesEnabled = true
        volumetricScale = 0.5f
        profiler.resetWindow()
        effectiveQualityParams = emptyMap()
        if (canRender) {
            firstValidFrameDrawn = false
            firstFrameOutputVerified = false
            outputEvidenceLevel = OutputEvidenceLevel.NONE
            readyStage = ReadyStage.FRAMEBUFFERS_READY
        }
    }

    companion object {
        private val SURFACE_COLOR = floatArrayOf(0.52f, 0.90f, 0.98f)
        private val FLOOR_COLOR = floatArrayOf(0.16f, 0.62f, 0.70f)
        private val IDENTITY = floatArrayOf(
            1f,0f,0f,0f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f,
        )
        val CANONICAL_6_PASSES = listOf(
            "SURFACE_GEOMETRY",
            "FLOOR_GEOMETRY",
            "CAUSTICS",
            "BUBBLES_3D",
            "VOLUMETRIC_LIGHT",
            "DEPTH_AWARE_COMPOSITE",
        )
        private val ALLOWED_INTERNAL_FBO_SAMPLERS = setOf(
            "VOLUMETRIC/uSceneDepth",
            "COMPOSITE/uTexture",
            "COMPOSITE/uSceneDepth",
        )
    }
}
