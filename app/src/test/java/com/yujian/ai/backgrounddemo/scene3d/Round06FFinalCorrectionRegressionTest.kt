package com.yujian.ai.backgrounddemo.scene3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES30
import androidx.test.core.app.ApplicationProvider
import com.yujian.ai.backgrounddemo.model.EffectiveRenderer
import com.yujian.ai.backgrounddemo.model.StaticBackgroundParticipation
import com.yujian.ai.backgrounddemo.model.WaterTabId
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.ActiveUniformInfo
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.ProgramCompileStatus
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.ShaderProgramId
import com.yujian.ai.backgrounddemo.scene3d.gl.SurfaceOutputImageValidator
import com.yujian.ai.backgrounddemo.scene3d.gl.V2FirstFrameState
import com.yujian.ai.backgrounddemo.scene3d.gl.V2LifecycleEvent
import com.yujian.ai.backgrounddemo.scene3d.gl.V2ReadyEvent
import com.yujian.ai.backgrounddemo.scene3d.gl.WaterGpuResourceManager
import com.yujian.ai.backgrounddemo.scene3d.gl.WaterScene3DRenderer
import com.yujian.ai.backgrounddemo.telemetry.EvidenceCaptureController
import com.yujian.ai.backgrounddemo.telemetry.EvidenceRuntimeSnapshot
import com.yujian.ai.backgrounddemo.telemetry.EvidenceZipExporterV2
import com.yujian.ai.backgrounddemo.telemetry.V2EvidenceExportCoordinator
import com.yujian.ai.backgrounddemo.telemetry.WaterLabTelemetryRecorder
import com.yujian.ai.backgrounddemo.ui.YujianBackgroundLabViewModel
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Round06-F Final Correction comprehensive regression suite covering P0-01..P0-04.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Round06FFinalCorrectionRegressionTest {

    private val contractsByHandle: Map<Int, ShaderUniformContract.ProgramContract> =
        ShaderUniformContract.allProgramContracts().mapIndexed { idx, c -> (idx + 201) to c }.toMap()

    private val handleByProgramId: Map<ShaderProgramId, Int> =
        ShaderUniformContract.allProgramContracts().mapIndexed { idx, c -> c.programId to (idx + 201) }.toMap()

    private fun allLinkedCompiler(): (ShaderProgramId, String, String) -> ProgramCompileStatus = { id, _, _ ->
        ProgramCompileStatus(
            programId = id,
            programHandle = handleByProgramId.getValue(id),
            failedStage = "NONE",
            vertexCompileStatus = true,
            vertexCompileLog = "",
            fragmentCompileStatus = true,
            fragmentCompileLog = "",
            programLinkStatus = true,
            programLinkLog = "",
            glError = GLES30.GL_NO_ERROR,
        )
    }

    private fun contractIntrospector(
        dropUniforms: Map<ShaderProgramId, Set<String>> = mapOf(
            ShaderProgramId.NEUTRAL to setOf("uTime"),
            ShaderProgramId.WIREFRAME to setOf("uTime"),
            ShaderProgramId.VOLUMETRIC to setOf("uNear", "uFar", "uStrength"),
        ),
        extraUniforms: Map<ShaderProgramId, List<ActiveUniformInfo>> = emptyMap(),
    ): ShaderUniformContract.GlProgramUniformIntrospector = object : ShaderUniformContract.GlProgramUniformIntrospector {
        override fun getActiveUniforms(program: Int): List<ActiveUniformInfo> {
            val contract = contractsByHandle[program] ?: return emptyList()
            val dropped = dropUniforms[contract.programId].orEmpty()
            val base = contract.expectations
                .filter { it.declaredInShader && it.name !in dropped }
                .mapIndexed { idx, exp -> ActiveUniformInfo(exp.name, 1, exp.type.glType, idx + 1) }
            return base + extraUniforms[contract.programId].orEmpty()
        }

        override fun getUniformLocation(program: Int, name: String): Int {
            val contract = contractsByHandle[program] ?: return -1
            val dropped = dropUniforms[contract.programId].orEmpty()
            val exp = contract.expectationFor(name) ?: return -1
            if (!exp.declaredInShader || name in dropped) return -1
            val index = contract.expectations.filter { it.declaredInShader }.indexOfFirst { it.name == name }
            return if (index >= 0) index + 1 else -1
        }
    }

    private fun makeInitializedRenderer(
        fboSuccess: Boolean = true,
    ): WaterScene3DRenderer {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler()
        renderer.uniformIntrospector = contractIntrospector()
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }
        renderer.glContextSetupHook = { renderer.seedDummyGpuHandlesForUnitTest() }
        var nextFboId = 30
        renderer.testFboCreator = { w, h ->
            val id = nextFboId++
            WaterGpuResourceManager.FboGpu(
                framebuffer = id,
                colorTex = id + 100,
                depthTex = id + 200,
                depthRbo = 0,
                width = w,
                height = h,
                complete = fboSuccess,
            )
        }
        renderer.init()
        return renderer
    }

    private fun makeScenePngBytes(w: Int = 64, h: Int = 64): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val fy = y.toFloat() / h
                val fx = x.toFloat() / w
                val r = (24 + (60 * kotlin.math.sin(fx * 10f)).coerceAtLeast(0f)).toInt()
                val g = (95 + (110 * (1f - fy))).toInt()
                val b = (150 + (80 * (1f - fy))).toInt()
                bmp.setPixel(x, y, Color.argb(255, r, g, b))
            }
        }
        return ByteArrayOutputStream().use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            bmp.recycle()
            it.toByteArray()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun verifiedLayerMap(auditStatus: String = "AUDIT_COMPLETE_NO_STATIC"): Map<String, Any> =
        WaterScene3DRenderer.CANONICAL_6_PASSES.associateWith { true } + mapOf(
            "surface_layer" to true,
            "floor_world_caustics_layer" to true,
            "water_body_scene_fbo" to true,
            "bubbles_3d_layer" to true,
            "volumetric_light_layer" to true,
            "depth_aware_composite" to true,
            "static_plate_sampled" to false,
            "audit_status" to auditStatus,
        )

    private fun buildValidBaseSnapshot(
        png: ByteArray = makeScenePngBytes(),
        sha: String = sha256Hex(png),
        auditStatus: String = "AUDIT_COMPLETE_NO_STATIC",
        captureSource: String = "PIXELCOPY_SURFACE",
        extraManifest: Map<String, Any> = emptyMap(),
    ): EvidenceRuntimeSnapshot {
        val diag = WaterScene3DRenderer(WaterScene3D()).diagnosticSnapshot().copy(
            generation = 2,
            surfaceOutputGeneration = 3,
            firstFrameOutputVerified = true,
            readyStage = "RENDERER_READY",
            actualRendererPath = "TAB03_V2_GLES3",
            glError = 0,
            staticResourceAuditStatus = auditStatus,
        )
        return EvidenceRuntimeSnapshot(
            contextGeneration = 2,
            surfaceGeneration = 3,
            frameId = 45L,
            timestampNanos = 1000L,
            actualRenderer = "TAB03_V2_GLES3",
            readyStage = "RENDERER_READY",
            outputEvidenceLevel = "SURFACE_OUTPUT_VERIFIED",
            effectiveParameters = emptyMap(),
            seed = 7L,
            waveSeedPhase = 0f,
            sceneConfig = emptyMap(),
            opticalConfig = emptyMap(),
            cameraMatrices = emptyMap(),
            diagnostic = diag,
            profilerSnapshot = emptyMap(),
            qualityLabel = "Q0",
            qualityTransitions = emptyList(),
            gpuCapabilities = mapOf("gpu_vendor" to "TestGPU"),
            capturedPngs = mapOf("05_TAB03_V2_DEFAULT" to png),
            captureManifest = mapOf(
                "shots" to listOf(
                    mapOf(
                        "name" to "05_TAB03_V2_DEFAULT",
                        "status" to "CAPTURED",
                        "host_instance_id" to 12L,
                        "context_generation" to 2,
                        "surface_generation" to 3,
                        "frame_id" to 45L,
                        "executed_passes" to WaterScene3DRenderer.CANONICAL_6_PASSES,
                        "capture_source" to captureSource,
                        "sha256" to sha,
                    ),
                ),
            ) + extraManifest,
            staticBackgroundMode = "STATIC_BACKGROUND_AUTO",
            staticBackgroundParticipation = "NONE_V2_EXCLUSIVE",
            v1HostMounted = false,
            independentLayerReport = verifiedLayerMap(auditStatus),
            textureSourceReport = mapOf("static_background_image" to "NOT_SAMPLED", "audit_status" to auditStatus),
            hostInstanceId = 12L,
        )
    }

    // ==================== P0-01: Surface Resize Closure ====================

    @Test
    fun `P01_01 first init then 1x1 then real size reaches RENDERER_READY cleanly`() {
        val renderer = makeInitializedRenderer()
        assertEquals(WaterScene3DRenderer.ReadyStage.WAITING_SURFACE_SIZE, renderer.readyStage)
        assertEquals(0, renderer.surfaceOutputGeneration)

        renderer.resize(1, 1)
        assertEquals(WaterScene3DRenderer.ReadyStage.WAITING_SURFACE_SIZE, renderer.readyStage)
        assertFalse(renderer.canRender)

        renderer.resize(1080, 2400)
        assertEquals(WaterScene3DRenderer.ReadyStage.FRAMEBUFFERS_READY, renderer.readyStage)
        assertEquals(1, renderer.surfaceOutputGeneration)
        assertTrue(renderer.canRender)

        renderer.render(0.1f, 1080, 2400)
        assertEquals(WaterScene3DRenderer.ReadyStage.FIRST_VALID_FRAME_SUBMITTED, renderer.readyStage)
        assertTrue(renderer.firstValidFrameDrawn)

        renderer.markOutputVerifying()
        assertEquals(WaterScene3DRenderer.ReadyStage.SURFACE_OUTPUT_VERIFYING, renderer.readyStage)

        renderer.markOutputVerified(WaterScene3DRenderer.OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED)
        renderer.markPresented()
        assertEquals(WaterScene3DRenderer.ReadyStage.RENDERER_READY, renderer.readyStage)
        assertTrue(renderer.firstFrameOutputVerified)
    }

    @Test
    fun `P01_02 real resize increments surfaceOutputGeneration and atomically clears output verification`() {
        val renderer = makeInitializedRenderer()
        renderer.resize(1080, 2400)
        renderer.render(0.2f, 1080, 2400)
        renderer.markOutputVerified(WaterScene3DRenderer.OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED)
        renderer.markPresented()
        assertEquals(1, renderer.surfaceOutputGeneration)
        assertTrue(renderer.firstFrameOutputVerified)
        assertTrue(renderer.firstValidFrameDrawn)
        assertEquals(WaterScene3DRenderer.OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED, renderer.outputEvidenceLevel)

        // Resize to landscape -> surfaceOutputGeneration=2 and verification state cleared atomically
        renderer.resize(2400, 1080)
        assertEquals(2, renderer.surfaceOutputGeneration)
        assertFalse("firstFrameOutputVerified must clear on real resize", renderer.firstFrameOutputVerified)
        assertFalse("firstValidFrameDrawn must clear on real resize", renderer.firstValidFrameDrawn)
        assertEquals(WaterScene3DRenderer.OutputEvidenceLevel.NONE, renderer.outputEvidenceLevel)
        assertEquals(WaterScene3DRenderer.ReadyStage.FRAMEBUFFERS_READY, renderer.readyStage)

        // Subsequent render + PixelCopy verification closes cleanly to RENDERER_READY
        renderer.render(0.4f, 2400, 1080)
        assertEquals(WaterScene3DRenderer.ReadyStage.FIRST_VALID_FRAME_SUBMITTED, renderer.readyStage)
        renderer.markOutputVerified(WaterScene3DRenderer.OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED)
        renderer.markPresented()
        assertEquals(WaterScene3DRenderer.ReadyStage.RENDERER_READY, renderer.readyStage)
    }

    @Test
    fun `P01_03 ViewModel handles resize RESOURCES_READY to V1 guard then OUTPUT_VERIFIED promotes V2`() {
        val vm = YujianBackgroundLabViewModel()
        vm.selectTab(WaterTabId.TAB03)
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.INITIALIZING, 21L, 1, 0, 1, 10L, "init"))
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.RESOURCES_READY, 21L, 1, 1, 2, 20L, "s1 ready"))
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.OUTPUT_VERIFIED, 21L, 1, 1, 3, 30L, "s1 verified"))

        assertEquals(EffectiveRenderer.TAB03_V2_ACTIVE, vm.uiState.value.actualRenderer)
        assertFalse(vm.uiState.value.v1HostAllowed)
        assertEquals(1, vm.uiState.value.v2SurfaceGeneration)

        // Surface resizes -> RESOURCES_READY(sgen=2): resets v2OutputVerified & remounts V1 startup protection
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.RESOURCES_READY, 21L, 1, 2, 4, 40L, "resized"))
        val duringResize = vm.uiState.value
        assertEquals(2, duringResize.v2SurfaceGeneration)
        assertFalse(duringResize.v2OutputVerified)
        assertFalse(duringResize.v2FirstFrameDrawn)
        assertEquals(EffectiveRenderer.TAB03_V2_INITIALIZING, duringResize.actualRenderer)
        assertTrue(duringResize.v1HostAllowed)
        assertEquals(StaticBackgroundParticipation.STARTUP_PROTECTION_V1, duringResize.staticBackgroundParticipation)

        // New surface generation finishes PixelCopy -> V2 re-promoted & V1 unmounts
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.OUTPUT_VERIFIED, 21L, 1, 2, 5, 50L, "s2 verified"))
        val afterResize = vm.uiState.value
        assertTrue(afterResize.v2OutputVerified)
        assertEquals(EffectiveRenderer.TAB03_V2_ACTIVE, afterResize.actualRenderer)
        assertFalse(afterResize.v1HostAllowed)
    }

    @Test
    fun `P01_04 duplicate same-size resize does not increment surfaceOutputGeneration or clear verification`() {
        val renderer = makeInitializedRenderer()
        renderer.resize(1080, 2400)
        renderer.render(0.1f, 1080, 2400)
        renderer.markOutputVerified(WaterScene3DRenderer.OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED)
        renderer.markPresented()
        assertEquals(1, renderer.surfaceOutputGeneration)
        assertEquals(WaterScene3DRenderer.ReadyStage.RENDERER_READY, renderer.readyStage)

        renderer.resize(1080, 2400)
        assertEquals(1, renderer.surfaceOutputGeneration)
        assertTrue(renderer.firstFrameOutputVerified)
        assertEquals(WaterScene3DRenderer.ReadyStage.RENDERER_READY, renderer.readyStage)
    }

    @Test
    fun `P01_05 ViewModel ignores stale OUTPUT_VERIFIED from older surfaceGeneration`() {
        val vm = YujianBackgroundLabViewModel()
        vm.selectTab(WaterTabId.TAB03)
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.RESOURCES_READY, 31L, 1, 2, 1, 10L, "s2 ready"))
        assertEquals(2, vm.uiState.value.v2SurfaceGeneration)
        assertFalse(vm.uiState.value.v2OutputVerified)

        // Late PixelCopy callback from old surfaceGeneration=1 MUST be rejected
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.OUTPUT_VERIFIED, 31L, 1, 1, 2, 20L, "stale s1 verified"))
        assertFalse("stale sgen=1 must not verify sgen=2", vm.uiState.value.v2OutputVerified)
        assertEquals(2, vm.uiState.value.v2SurfaceGeneration)
        assertTrue(vm.uiState.value.v1HostAllowed)
    }

    @Test
    fun `P01_06 failed FBO on resize enters FAILED with frozenInitFailure and ViewModel falls back to V1`() {
        val renderer = makeInitializedRenderer(fboSuccess = false)
        renderer.resize(1280, 720)
        assertEquals(WaterScene3DRenderer.ReadyStage.FAILED, renderer.readyStage)
        assertNotNull(renderer.frozenInitFailure)
        assertTrue(renderer.frozenInitFailure!!.failureReason.contains("SURFACE_FBO_INCOMPLETE"))

        val vm = YujianBackgroundLabViewModel()
        vm.selectTab(WaterTabId.TAB03)
        vm.onV2LifecycleEvent(
            V2ReadyEvent(
                event = V2LifecycleEvent.FAILED,
                hostInstanceId = 41L,
                contextGeneration = 1,
                surfaceGeneration = 0,
                sequence = 1,
                timestampNanos = 10L,
                reason = renderer.frozenInitFailure!!.failureReason,
                firstFrameState = V2FirstFrameState.FAILED,
                initFailure = renderer.frozenInitFailure,
            ),
        )
        assertEquals(EffectiveRenderer.TAB03_V2_FALLBACK, vm.uiState.value.actualRenderer)
        assertTrue(vm.uiState.value.v1HostAllowed)
    }

    @Test
    fun `P01_07 new surface OUTPUT_VERIFIED clears prior stall and fallback cleanly`() {
        val vm = YujianBackgroundLabViewModel()
        vm.selectTab(WaterTabId.TAB03)
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.FAILED, 51L, 1, 1, 1, 10L, "old surface stall"))
        assertEquals(EffectiveRenderer.TAB03_V2_FALLBACK, vm.uiState.value.actualRenderer)
        assertNotNull(vm.uiState.value.v2StallReason)

        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.RESOURCES_READY, 51L, 1, 2, 2, 20L, "resized s2"))
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.OUTPUT_VERIFIED, 51L, 1, 2, 3, 30L, "s2 verified"))
        assertEquals(EffectiveRenderer.TAB03_V2_ACTIVE, vm.uiState.value.actualRenderer)
        assertNull(vm.uiState.value.v2StallReason)
        assertFalse(vm.uiState.value.v1HostAllowed)
    }

    // ==================== P0-02: Snapshot Freeze & Capture Source ====================

    @Test
    fun `P02_01 EvidenceCaptureController freezes Shot 05 immediately before Shot 06 and before restore`() {
        val goodPng = makeScenePngBytes()
        var currentPhase = "INIT"
        val timeline = mutableListOf<String>()
        var frozenSnapshotAtShot05: EvidenceRuntimeSnapshot? = null

        val capturer = object : EvidenceCaptureController.FrameCapturer {
            override fun applyMode(spec: EvidenceCaptureController.ShotSpec, onValidFrame: () -> Unit) = onValidFrame()
            override fun captureCurrentFrame(spec: EvidenceCaptureController.ShotSpec): ByteArray? = null
            override fun captureCurrentFrameWithMetadata(spec: EvidenceCaptureController.ShotSpec): EvidenceCaptureController.CapturedFrame {
                currentPhase = spec.name
                timeline.add("CAPTURE:${spec.name}")
                val passes = when (spec.name) {
                    "05_TAB03_V2_DEFAULT" -> WaterScene3DRenderer.CANONICAL_6_PASSES
                    "15_TAB03_V2_VOLUME_LIGHT_ONLY" -> listOf("VOLUMETRIC_LIGHT", "DEPTH_AWARE_COMPOSITE")
                    else -> listOf("SURFACE_GEOMETRY")
                }
                val snap = if (spec.name == "05_TAB03_V2_DEFAULT") buildValidBaseSnapshot(goodPng) else null
                return EvidenceCaptureController.CapturedFrame(
                    png = goodPng,
                    metadata = EvidenceCaptureController.ShotCaptureMetadata(
                        hostInstanceId = 12L,
                        contextGeneration = 2,
                        surfaceGeneration = 3,
                        frameId = 45L,
                        executedPasses = passes,
                        captureSource = "PIXELCOPY_SURFACE",
                        frozenRuntimeSnapshot = snap,
                    ),
                )
            }

            override fun restoreUserState() {
                currentPhase = "RESTORED"
                timeline.add("RESTORE")
            }

            override fun abort() {}
        }
        val ctrl = EvidenceCaptureController(capturer)
        val results = ctrl.runAll(
            onValidFrameWait = { _, cb -> cb(true) },
            onProgress = { _, _ -> },
            onShotCaptured = { shot, _ ->
                if (shot.spec.name == "05_TAB03_V2_DEFAULT") {
                    frozenSnapshotAtShot05 = shot.frozenRuntimeSnapshot
                    timeline.add("FROZEN_SHOT05_AT:$currentPhase")
                }
            },
        )
        assertEquals(15, results.size)
        assertNotNull(frozenSnapshotAtShot05)
        val freezeIdx = timeline.indexOf("FROZEN_SHOT05_AT:05_TAB03_V2_DEFAULT")
        val shot06Idx = timeline.indexOf("CAPTURE:06_TAB03_V2_STATIC")
        val restoreIdx = timeline.indexOf("RESTORE")
        assertTrue("Shot 05 snapshot must freeze BEFORE Shot 06", freezeIdx in 0 until shot06Idx)
        assertTrue("Shot 05 snapshot must freeze BEFORE restoreUserState", freezeIdx < restoreIdx)
    }

    @Test
    fun `P02_02 Shot 15 VOLUME_LIGHT_ONLY and post-restore do not overwrite frozen Shot 05 snapshot`() {
        val shot05Frozen = buildValidBaseSnapshot()
        val shot15OrRestoredFallback = shot05Frozen.copy(
            frameId = 99L,
            independentLayerReport = mapOf("SURFACE_GEOMETRY" to false, "VOLUMETRIC_LIGHT" to true),
            diagnostic = shot05Frozen.diagnostic.copy(
                passOrder = listOf("VOLUMETRIC_LIGHT", "DEPTH_AWARE_COMPOSITE"),
                staticResourceAuditStatus = "AUDIT_INCOMPLETE",
            ),
        )
        val png = makeScenePngBytes()
        val finalSnap = V2EvidenceExportCoordinator.finalizeFrozenShot05Snapshot(
            frozenShot05 = shot05Frozen,
            fallbackSnapshot = shot15OrRestoredFallback,
            capturedPngs = mapOf("05_TAB03_V2_DEFAULT" to png),
            captureManifest = shot05Frozen.captureManifest,
        )
        assertEquals(45L, finalSnap.frameId)
        assertEquals("AUDIT_COMPLETE_NO_STATIC", finalSnap.diagnostic.staticResourceAuditStatus)
        assertEquals(true, finalSnap.independentLayerReport["SURFACE_GEOMETRY"])
        assertEquals("PENDING_REVIEW", EvidenceZipExporterV2.evaluateG12Gate(finalSnap, true, true, null).status)
    }

    @Test
    fun `P02_03 V1 and Master shots in capture_manifest use host -1L context 0 and WINDOW_PIXELCOPY`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val png = makeScenePngBytes()
        val sha = sha256Hex(png)
        val base = buildValidBaseSnapshot(png, sha)
        val snapWithV1 = base.copy(
            capturedPngs = base.capturedPngs + mapOf(
                "01_ORIGINAL_MASTER" to png,
                "02_TAB01_V1" to png,
            ),
            captureManifest = mapOf(
                "method" to "PIXELCOPY_SURFACE",
                "shots" to listOf(
                    mapOf("name" to "01_ORIGINAL_MASTER", "status" to "CAPTURED", "host_instance_id" to 12L, "capture_source" to "WINDOW_PIXELCOPY", "sha256" to sha),
                    mapOf("name" to "02_TAB01_V1", "status" to "CAPTURED", "host_instance_id" to 12L, "capture_source" to "WINDOW_PIXELCOPY", "sha256" to sha),
                    mapOf(
                        "name" to "05_TAB03_V2_DEFAULT", "status" to "CAPTURED",
                        "host_instance_id" to 12L, "context_generation" to 2, "surface_generation" to 3,
                        "frame_id" to 45L, "executed_passes" to WaterScene3DRenderer.CANONICAL_6_PASSES,
                        "capture_source" to "PIXELCOPY_SURFACE", "sha256" to sha,
                    ),
                ),
            ),
        )
        val zipRes = EvidenceZipExporterV2.exportImmutable(context, WaterLabTelemetryRecorder(), snapWithV1)
        ZipFile(zipRes.zipFile).use { zip ->
            val cm = JSONObject(zip.getInputStream(zip.getEntry("05_VISUAL_CAPTURE/capture_manifest.json")!!).bufferedReader().readText())
            val shots = cm.getJSONArray("shots")
            for (i in 0 until shots.length()) {
                val obj = shots.getJSONObject(i)
                when (obj.getString("shot")) {
                    "01_ORIGINAL_MASTER", "02_TAB01_V1" -> {
                        assertEquals(-1L, obj.getLong("host_instance_id"))
                        assertEquals(0, obj.getInt("context_generation"))
                        assertEquals("WINDOW_PIXELCOPY", obj.getString("capture_source"))
                    }
                    "05_TAB03_V2_DEFAULT" -> {
                        assertEquals(12L, obj.getLong("host_instance_id"))
                        assertEquals(2, obj.getInt("context_generation"))
                        assertEquals(3, obj.getInt("surface_generation"))
                        assertEquals(45L, obj.getLong("frame_id"))
                    }
                }
            }
        }
    }

    @Test
    fun `P02_04 restoreUserState still runs in finally if capturer throws mid-sequence`() {
        var restored = false
        val capturer = object : EvidenceCaptureController.FrameCapturer {
            override fun applyMode(spec: EvidenceCaptureController.ShotSpec, onValidFrame: () -> Unit) = onValidFrame()
            override fun captureCurrentFrame(spec: EvidenceCaptureController.ShotSpec): ByteArray? = null
            override fun captureCurrentFrameWithMetadata(spec: EvidenceCaptureController.ShotSpec): EvidenceCaptureController.CapturedFrame {
                if (spec.name == "06_TAB03_V2_STATIC") throw IllegalStateException("simulated capture failure")
                return EvidenceCaptureController.CapturedFrame(null)
            }
            override fun restoreUserState() { restored = true }
            override fun abort() {}
        }
        val ctrl = EvidenceCaptureController(capturer)
        var threw = false
        try {
            ctrl.runAll(onValidFrameWait = { _, cb -> cb(true) }, onProgress = { _, _ -> })
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertTrue("finally MUST restoreUserState even on exception", restored)
    }

    @Test
    fun `P02_05 GL_READBACK_BACKUP captureSource is marked in manifest and blocked from passing G12`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val png = makeScenePngBytes()
        val sha = sha256Hex(png)
        val snap = buildValidBaseSnapshot(png, sha, captureSource = "GL_READBACK_BACKUP")
        val res = EvidenceZipExporterV2.exportImmutable(context, WaterLabTelemetryRecorder(), snap)
        ZipFile(res.zipFile).use { zip ->
            val gates = JSONObject(zip.getInputStream(zip.getEntry("09_ACCEPTANCE/gate_results.json")!!).bufferedReader().readText())
            val g12 = gates.getJSONObject("G12_STATIC_BACKGROUND_INDEPENDENCE")
            assertEquals("FAILED", g12.getString("status"))
            assertTrue(g12.getString("evidence").contains("CAPTURE_SOURCE_NOT_SURFACE_PIXELCOPY:GL_READBACK_BACKUP"))
            val cm = JSONObject(zip.getInputStream(zip.getEntry("05_VISUAL_CAPTURE/capture_manifest.json")!!).bufferedReader().readText())
            assertFalse(cm.getBoolean("independent_3d_output_is_pure_3d"))
        }
    }

    @Test
    fun `P02_06 failed Shot 05 export still includes honest init_failure_diagnostics without fake CAPTURED`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val initFail = ShaderUniformContract.InitFailureRecord(
            failureReason = "SHADER_COMPILE_FAILED: VOLUMETRIC/FRAGMENT",
            lastSuccessfulStage = "MESH_READY",
            failedProgram = "VOLUMETRIC",
            shaderStage = "FRAGMENT",
            shaderCompileStatus = mapOf("VOLUMETRIC" to false),
            shaderCompileLog = "syntax error",
            programLinkStatus = emptyMap(),
            programLinkLog = "",
            missingRequiredUniforms = emptyList(),
            optimizedOutUniforms = emptyList(),
            activeUniforms = emptyMap(),
            uniformTypeMismatches = emptyList(),
            contractMismatches = emptyList(),
            glError = GLES30.GL_INVALID_OPERATION,
            contextGeneration = 1,
            sourceSha = "deadbeef",
        )
        val diag = WaterScene3DRenderer(WaterScene3D()).diagnosticSnapshot().copy(
            generation = 1,
            readyStage = "FAILED",
            initFailure = initFail,
        )
        val snap = buildValidBaseSnapshot().copy(
            capturedPngs = emptyMap(),
            captureManifest = emptyMap(),
            readyStage = "FAILED",
            actualRenderer = "TAB03_V2_FAILED",
            diagnostic = diag,
            initFailure = initFail,
        )
        val res = EvidenceZipExporterV2.exportImmutable(context, WaterLabTelemetryRecorder(), snap)
        ZipFile(res.zipFile).use { zip ->
            val initJson = JSONObject(zip.getInputStream(zip.getEntry("04_RENDER_GRAPH/init_failure_diagnostics.json")!!).bufferedReader().readText())
            assertEquals("SHADER_COMPILE_FAILED: VOLUMETRIC/FRAGMENT", initJson.getString("failure_reason"))
            val cm = JSONObject(zip.getInputStream(zip.getEntry("05_VISUAL_CAPTURE/capture_manifest.json")!!).bufferedReader().readText())
            assertEquals(0, cm.getInt("captured_count"))
            assertFalse(cm.getBoolean("independent_3d_output_is_pure_3d"))
        }
    }

    // ==================== P0-03: Runtime Static Audit & G12 Zero False Positives ====================

    @Test
    fun `P03_01 fresh WaterScene3DRenderer starts with UNKNOWN audit status before any GL draw`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        assertEquals(WaterScene3DRenderer.StaticResourceAuditStatus.UNKNOWN, renderer.staticResourceAuditStatus)
        assertEquals("UNKNOWN", renderer.independentLayerReport()["audit_status"])
        assertEquals("UNKNOWN", renderer.textureSourceReport()["audit_status"])
    }

    @Test
    fun `P03_02 full 6-pass render yields AUDIT_COMPLETE_NO_STATIC and only internal FBO textures`() {
        val renderer = makeInitializedRenderer()
        renderer.resize(1080, 1920)
        renderer.render(0.5f, 1080, 1920)

        assertEquals(WaterScene3DRenderer.StaticResourceAuditStatus.AUDIT_COMPLETE_NO_STATIC, renderer.staticResourceAuditStatus)
        val layers = renderer.independentLayerReport()
        val tex = renderer.textureSourceReport()
        assertEquals(false, layers["static_plate_sampled"])
        assertEquals("AUDIT_COMPLETE_NO_STATIC", layers["audit_status"])
        assertEquals("NOT_SAMPLED", tex["static_background_image"])
        assertEquals("AUDIT_COMPLETE_NO_STATIC", tex["audit_status"])
        @Suppress("UNCHECKED_CAST")
        val passTex = layers["audited_textures_by_pass"] as Map<String, List<String>>
        assertTrue(passTex["FLOOR_GEOMETRY"]!!.isEmpty())
        assertTrue(passTex["SURFACE_GEOMETRY"]!!.isEmpty())
        assertTrue(passTex["BUBBLES_3D"]!!.isEmpty())
        assertTrue(passTex["VOLUMETRIC_LIGHT"]!!.single().startsWith("GL_TEXTURE0:FBO_DEPTH("))
        assertTrue(passTex["DEPTH_AWARE_COMPOSITE"]!!.any { it.startsWith("GL_TEXTURE0:FBO_VOL_COLOR(") })
        assertTrue(passTex["DEPTH_AWARE_COMPOSITE"]!!.any { it.startsWith("GL_TEXTURE1:FBO_DEPTH(") })
    }

    @Test
    fun `P03_03 partial 6-pass render sets AUDIT_INCOMPLETE and forces G12 FAILED`() {
        val renderer = makeInitializedRenderer()
        renderer.resize(1080, 1920)
        renderer.bubblesEnabled = false
        renderer.render(0.5f, 1080, 1920)

        assertEquals(WaterScene3DRenderer.StaticResourceAuditStatus.AUDIT_INCOMPLETE, renderer.staticResourceAuditStatus)
        assertEquals("AUDIT_INCOMPLETE", renderer.textureSourceReport()["static_background_image"])

        val incompleteSnap = buildValidBaseSnapshot(auditStatus = "AUDIT_INCOMPLETE")
        val decision = EvidenceZipExporterV2.evaluateG12Gate(incompleteSnap, true, true, null)
        assertEquals("FAILED", decision.status)
    }

    @Test
    fun `P03_04 unexpected static texture or sampler marks STATIC_RESOURCE_SAMPLED and fails G12 even with visual approval`() {
        val renderer = makeInitializedRenderer()
        renderer.resize(1080, 1920)
        renderer.testUnexpectedStaticTextures = listOf("COMPOSITE:EXTERNAL_BITMAP_2147")
        renderer.render(0.5f, 1080, 1920)

        assertEquals(WaterScene3DRenderer.StaticResourceAuditStatus.STATIC_RESOURCE_SAMPLED, renderer.staticResourceAuditStatus)
        assertEquals(true, renderer.independentLayerReport()["static_plate_sampled"])
        assertEquals("STATIC_RESOURCE_SAMPLED", renderer.textureSourceReport()["static_background_image"])

        val injectedSnap = buildValidBaseSnapshot(
            auditStatus = "STATIC_RESOURCE_SAMPLED",
            extraManifest = mapOf("g12_device_visual_approved" to true),
        ).let {
            it.copy(
                independentLayerReport = it.independentLayerReport + ("static_plate_sampled" to true),
                textureSourceReport = it.textureSourceReport + ("static_background_image" to "STATIC_RESOURCE_SAMPLED"),
            )
        }
        val decision = EvidenceZipExporterV2.evaluateG12Gate(injectedSnap, true, true, null)
        assertEquals("FAILED", decision.status)
        assertNotEquals("PASS", decision.status)
    }

    @Test
    fun `P03_05 UNKNOWN audit status yields NOT_RUN and sets independent_3d_output_is_pure_3d to false`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val snap = buildValidBaseSnapshot(auditStatus = "UNKNOWN", extraManifest = mapOf("g12_device_visual_approved" to true))
        val res = EvidenceZipExporterV2.exportImmutable(context, WaterLabTelemetryRecorder(), snap)
        ZipFile(res.zipFile).use { zip ->
            val gates = JSONObject(zip.getInputStream(zip.getEntry("09_ACCEPTANCE/gate_results.json")!!).bufferedReader().readText())
            assertEquals("NOT_RUN", gates.getJSONObject("G12_STATIC_BACKGROUND_INDEPENDENCE").getString("status"))
            val cm = JSONObject(zip.getInputStream(zip.getEntry("05_VISUAL_CAPTURE/capture_manifest.json")!!).bufferedReader().readText())
            assertFalse(cm.getBoolean("independent_3d_output_is_pure_3d"))
        }
    }

    @Test
    fun `P03_06 SHA mismatch missing manifest entry or glError forces G12 FAILED even with visual approval`() {
        val approved = mapOf("g12_device_visual_approved" to true)
        val badSha = buildValidBaseSnapshot(sha = "000000000000", extraManifest = approved)
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(badSha, true, true, null).status)

        val missingManifest = buildValidBaseSnapshot(extraManifest = mapOf("shots" to emptyList<Any>(), "g12_device_visual_approved" to true))
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(missingManifest, true, true, null).status)

        val glErr = buildValidBaseSnapshot(extraManifest = approved).let {
            it.copy(diagnostic = it.diagnostic.copy(glError = GLES30.GL_OUT_OF_MEMORY))
        }
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(glErr, true, true, null).status)
    }

    // ==================== P0-04: Strict RenderMetadata ====================

    @Test
    fun `P04_01 PURE_3D_DEFAULT requires all 6 canonical passes and rejects PRESENT_BLIT substitution`() {
        val png = makeScenePngBytes()
        val missingBubble = SurfaceOutputImageValidator.RenderMetadata(
            hostInstanceId = 1L,
            contextGeneration = 1,
            surfaceGeneration = 1,
            frameId = 5L,
            executedPasses = listOf("FLOOR_GEOMETRY", "CAUSTICS", "SURFACE_GEOMETRY", "VOLUMETRIC_LIGHT", "DEPTH_AWARE_COMPOSITE", "PRESENT_BLIT"),
            captureSource = "PIXELCOPY_SURFACE",
        )
        val rejected = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = missingBubble,
            profile = SurfaceOutputImageValidator.ValidationProfile.PURE_3D_DEFAULT,
            requireLiveMetadata = true,
        )
        assertFalse(rejected.valid)
        assertTrue(rejected.reason.contains("MISSING_6_PASSES_FOR_PURE_3D_DEFAULT"))
        assertTrue(rejected.reason.contains("BUBBLES_3D"))

        val all6 = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = missingBubble.copy(executedPasses = WaterScene3DRenderer.CANONICAL_6_PASSES),
            profile = SurfaceOutputImageValidator.ValidationProfile.PURE_3D_DEFAULT,
            requireLiveMetadata = true,
        )
        assertTrue("All 6 canonical passes should satisfy PURE_3D_DEFAULT: ${all6.reason}", all6.valid)
    }

    @Test
    fun `P04_02 exportImmutable never backfills missing manifest metadata from snapshot or passOrder`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val png = makeScenePngBytes()
        val sha = sha256Hex(png)
        // Snapshot itself has valid host=12, ctx=2, surf=3, frame=45, but Shot 05 manifest entry omits them!
        val incompleteManifestSnap = buildValidBaseSnapshot(png, sha).copy(
            captureManifest = mapOf(
                "shots" to listOf(
                    mapOf(
                        "name" to "05_TAB03_V2_DEFAULT",
                        "status" to "CAPTURED",
                        "sha256" to sha,
                    ),
                ),
            ),
        )
        val res = EvidenceZipExporterV2.exportImmutable(context, WaterLabTelemetryRecorder(), incompleteManifestSnap)
        ZipFile(res.zipFile).use { zip ->
            val cm = JSONObject(zip.getInputStream(zip.getEntry("05_VISUAL_CAPTURE/capture_manifest.json")!!).bufferedReader().readText())
            assertFalse(cm.getBoolean("independent_3d_output_is_pure_3d"))
            val shots = cm.getJSONArray("shots")
            val shot05 = (0 until shots.length()).map { shots.getJSONObject(it) }
                .first { it.getString("shot") == "05_TAB03_V2_DEFAULT" }
            assertEquals("INVALID_IMAGE", shot05.getString("status"))
            val gates = JSONObject(zip.getInputStream(zip.getEntry("09_ACCEPTANCE/gate_results.json")!!).bufferedReader().readText())
            assertEquals("FAILED", gates.getJSONObject("G12_STATIC_BACKGROUND_INDEPENDENCE").getString("status"))
        }
    }
}
