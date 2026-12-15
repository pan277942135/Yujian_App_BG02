package com.yujian.ai.backgrounddemo.scene3d

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES30
import androidx.test.core.app.ApplicationProvider
import com.yujian.ai.backgrounddemo.model.EffectiveRenderer
import com.yujian.ai.backgrounddemo.model.StaticBackgroundMode
import com.yujian.ai.backgrounddemo.model.WaterTabId
import com.yujian.ai.backgrounddemo.scene3d.gl.GLShaderSource
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.ActiveUniformInfo
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.ProgramCompileStatus
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.ShaderProgramId
import com.yujian.ai.backgrounddemo.scene3d.gl.ShaderUniformContract.UniformRequirement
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
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Round06-F Final Correction targeted tests (P0-00 through P0-04).
 *
 * NOTE: Hardware GPU runtime is unavailable in container Robolectric JVM tests, so GL program
 * compile/link and glGetActiveUniform queries run against contract-faithful test stubs and
 * hardware verification stays explicitly tagged GPU_RUNTIME_PENDING.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class P00ToP04FinalCorrectionTest {

    private val contractsByHandle: Map<Int, ShaderUniformContract.ProgramContract> =
        ShaderUniformContract.allProgramContracts().mapIndexed { idx, c -> (idx + 101) to c }.toMap()

    private val handleByProgramId: Map<ShaderProgramId, Int> =
        ShaderUniformContract.allProgramContracts().mapIndexed { idx, c -> c.programId to (idx + 101) }.toMap()

    private fun allLinkedCompiler(
        override: ((ShaderProgramId) -> ProgramCompileStatus?)? = null,
    ): (ShaderProgramId, String, String) -> ProgramCompileStatus = { id, _, _ ->
        override?.invoke(id) ?: ProgramCompileStatus(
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
        dropUniforms: Map<ShaderProgramId, Set<String>> = emptyMap(),
        typeOverrides: Map<Pair<ShaderProgramId, String>, Int> = emptyMap(),
    ): ShaderUniformContract.GlProgramUniformIntrospector {
        return object : ShaderUniformContract.GlProgramUniformIntrospector {
            override fun getActiveUniforms(program: Int): List<ActiveUniformInfo> {
                val contract = contractsByHandle[program] ?: return emptyList()
                val dropped = dropUniforms[contract.programId].orEmpty()
                return contract.expectations
                    .filter { it.declaredInShader && it.name !in dropped }
                    .mapIndexed { idx, exp ->
                        val glType = typeOverrides[contract.programId to exp.name] ?: exp.type.glType
                        ActiveUniformInfo(exp.name, 1, glType, idx + 1)
                    }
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
    }

    private fun makeScenePngBytes(w: Int = 64, h: Int = 64): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val fy = y.toFloat() / h
                val fx = x.toFloat() / w
                val r = (22 + 70 * kotlin.math.sin(fx * 12f).toFloat().coerceAtLeast(0f)).toInt()
                val g = (98 + 100 * (1f - fy)).toInt()
                val b = (155 + 75 * (1f - fy)).toInt()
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
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // ---------- P0-00 Tests ----------

    @Test
    fun `P0-00 all 7 shader programs have consistent GLSL vs Kotlin contracts`() {
        val contracts = ShaderUniformContract.allProgramContracts()
        assertEquals(7, contracts.size)
        contracts.forEach { contract ->
            val declared = ShaderUniformContract.parseGlslUniforms(contract.vertexSrc + "\n" + contract.fragmentSrc)
            contract.expectations.filter { it.declaredInShader }.forEach { exp ->
                assertTrue(
                    "${contract.programId} contract expectation '${exp.name}' missing from GLSL",
                    declared.containsKey(exp.name),
                )
                assertEquals(
                    "${contract.programId}/${exp.name} type mismatch between GLSL and Kotlin contract",
                    declared[exp.name],
                    exp.type.glslTypeName,
                )
            }
        }
        // Explicitly verify previously failing uniforms are classified as OPTIONAL_OPTIMIZED_OUT
        val byId = contracts.associateBy { it.programId }
        assertTrue(byId.getValue(ShaderProgramId.NEUTRAL).isKnownOptional("uTime"))
        assertTrue(byId.getValue(ShaderProgramId.WIREFRAME).isKnownOptional("uTime"))
        assertTrue(byId.getValue(ShaderProgramId.VOLUMETRIC).isKnownOptional("uNear"))
        assertTrue(byId.getValue(ShaderProgramId.VOLUMETRIC).isKnownOptional("uFar"))
        assertTrue(byId.getValue(ShaderProgramId.VOLUMETRIC).isKnownOptional("uStrength"))
        // And WORLD_CAUSTICS requires uWaveMeta
        assertTrue(byId.getValue(ShaderProgramId.WORLD_CAUSTICS).isRequired("uWaveMeta"))
    }

    @Test
    fun `P0-00 NEUTRAL uTime and VOLUMETRIC uNear uFar optimized out does not falsely block init`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler()
        renderer.uniformIntrospector = contractIntrospector(
            dropUniforms = mapOf(
                ShaderProgramId.NEUTRAL to setOf("uTime"),
                ShaderProgramId.WIREFRAME to setOf("uTime"),
                ShaderProgramId.VOLUMETRIC to setOf("uNear", "uFar", "uStrength"),
            ),
        )
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }
        renderer.glContextSetupHook = { renderer.seedDummyGpuHandlesForUnitTest() }

        renderer.init()

        assertEquals(WaterScene3DRenderer.ReadyStage.WAITING_SURFACE_SIZE, renderer.readyStage)
        assertEquals(null, renderer.frozenInitFailure)
        val report = renderer.lastUniformValidationReport
        assertNotNull(report)
        assertTrue("Optimized-out optional uniforms must not fail init: ${report?.allErrors}", report!!.valid)
        assertTrue(report.missingRequiredUniforms.isEmpty())
        assertTrue("NEUTRAL/uTime" in report.optimizedOutUniforms)
        assertTrue("VOLUMETRIC/uNear" in report.optimizedOutUniforms)
        assertTrue("VOLUMETRIC/uFar" in report.optimizedOutUniforms)
    }

    @Test
    fun `P0-00 missing REQUIRED_ACTIVE uniform fails init accurately even when GL error is 0`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler()
        renderer.uniformIntrospector = contractIntrospector(
            dropUniforms = mapOf(
                ShaderProgramId.SURFACE_OPTICS to setOf("uCameraPos"),
            ),
        )
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }
        renderer.glContextSetupHook = { renderer.seedDummyGpuHandlesForUnitTest() }

        renderer.init()

        assertEquals(WaterScene3DRenderer.ReadyStage.FAILED, renderer.readyStage)
        val failure = renderer.frozenInitFailure
        assertNotNull(failure)
        assertEquals(0, failure!!.glError)
        assertEquals("CONTEXT_READY", failure.lastSuccessfulStage)
        assertEquals("SURFACE_OPTICS", failure.failedProgram)
        assertEquals("UNIFORM_CONTRACT", failure.shaderStage)
        assertTrue(failure.failureReason.contains("REQUIRED_UNIFORM_BINDING_CONTRACT_FAILED"))
        assertTrue(failure.failureReason.contains("SURFACE_OPTICS/uCameraPos"))
        assertTrue("SURFACE_OPTICS/uCameraPos" in failure.missingRequiredUniforms)
    }

    @Test
    fun `P0-00 uniform type mismatch fails init accurately when GL error is 0`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler()
        renderer.uniformIntrospector = contractIntrospector(
            typeOverrides = mapOf(
                (ShaderProgramId.COMPOSITE to "uIntensity") to GLES30.GL_INT,
            ),
        )
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }
        renderer.glContextSetupHook = { renderer.seedDummyGpuHandlesForUnitTest() }

        renderer.init()

        assertEquals(WaterScene3DRenderer.ReadyStage.FAILED, renderer.readyStage)
        val failure = renderer.frozenInitFailure
        assertNotNull(failure)
        assertEquals(0, failure!!.glError)
        assertEquals("COMPOSITE", failure.failedProgram)
        assertTrue(failure.failureReason.contains("TYPE_MISMATCH"))
        assertTrue(failure.uniformTypeMismatches.any { it.contains("COMPOSITE/uIntensity") })
    }

    @Test
    fun `P0-00 shader compile failure preserves failed program stage and compile log`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler { id ->
            if (id == ShaderProgramId.VOLUMETRIC) {
                ProgramCompileStatus(
                    programId = id,
                    programHandle = 0,
                    failedStage = "FRAGMENT",
                    vertexCompileStatus = true,
                    vertexCompileLog = "",
                    fragmentCompileStatus = false,
                    fragmentCompileLog = "ERROR: 0:42: 'badSymbol' : undeclared identifier",
                    programLinkStatus = false,
                    programLinkLog = "",
                    glError = GLES30.GL_INVALID_OPERATION,
                )
            } else null
        }
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }

        renderer.init()

        assertEquals(WaterScene3DRenderer.ReadyStage.FAILED, renderer.readyStage)
        val failure = renderer.frozenInitFailure!!
        assertEquals("VOLUMETRIC", failure.failedProgram)
        assertEquals("FRAGMENT", failure.shaderStage)
        assertTrue(failure.failureReason.contains("SHADER_COMPILE_FAILED: VOLUMETRIC/FRAGMENT"))
        assertFalse(failure.failureReason.contains("init failed at FAILED gl=0x0"))
        assertTrue(failure.shaderCompileLog.contains("badSymbol"))
        assertEquals(false, failure.shaderCompileStatus["VOLUMETRIC"])
    }

    @Test
    fun `P0-00 program link failure preserves link status and link log`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler { id ->
            if (id == ShaderProgramId.BUBBLES) {
                ProgramCompileStatus(
                    programId = id,
                    programHandle = 0,
                    failedStage = "LINK",
                    vertexCompileStatus = true,
                    vertexCompileLog = "",
                    fragmentCompileStatus = true,
                    fragmentCompileLog = "",
                    programLinkStatus = false,
                    programLinkLog = "ERROR: Varying 'vViewAlpha' type mismatch between VS and FS",
                    glError = GLES30.GL_NO_ERROR,
                )
            } else null
        }
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }

        renderer.init()

        assertEquals(WaterScene3DRenderer.ReadyStage.FAILED, renderer.readyStage)
        val failure = renderer.frozenInitFailure!!
        assertEquals("BUBBLES", failure.failedProgram)
        assertEquals("LINK", failure.shaderStage)
        assertTrue(failure.failureReason.contains("PROGRAM_LINK_FAILED: BUBBLES"))
        assertTrue(failure.programLinkLog.contains("vViewAlpha"))
        assertEquals(false, failure.programLinkStatus["BUBBLES"])
    }

    @Test
    fun `P0-00 complete failure snapshot survives GPU resource release and exports cleanly`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler()
        renderer.uniformIntrospector = contractIntrospector(
            dropUniforms = mapOf(ShaderProgramId.NEUTRAL to setOf("uBaseColor")),
        )
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }
        renderer.glContextSetupHook = { renderer.seedDummyGpuHandlesForUnitTest() }

        renderer.init()
        val diagBeforeRelease = renderer.diagnosticSnapshot()
        val failBeforeRelease = renderer.frozenInitFailure
        assertNotNull(failBeforeRelease)

        // Simulate host unmount + GPU release after failure
        renderer.release()
        assertEquals(WaterScene3DRenderer.ReadyStage.RELEASED, renderer.readyStage)
        assertNotNull("frozenInitFailure must survive release()", renderer.frozenInitFailure)

        val vm = YujianBackgroundLabViewModel()
        vm.selectTab(WaterTabId.TAB03)
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.INITIALIZING, 77L, 1, 1, 1, 10L, "init"))
        vm.onV2LifecycleEvent(
            V2ReadyEvent(
                event = V2LifecycleEvent.FAILED,
                hostInstanceId = 77L,
                contextGeneration = 1,
                surfaceGeneration = 1,
                sequence = 2,
                timestampNanos = 20L,
                reason = failBeforeRelease!!.failureReason,
                firstFrameState = V2FirstFrameState.FAILED,
                initFailure = failBeforeRelease,
                diagnostic = diagBeforeRelease,
            ),
        )
        // Host unmounts on failure -> RELEASED event fires
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.RELEASED, 77L, 1, 1, 3, 30L, "host released"))

        val state = vm.uiState.value
        assertEquals(V2FirstFrameState.FAILED, state.v2FirstFrameState)
        assertNotNull(state.v2InitFailure)
        assertTrue(state.v2StallReason!!.contains("NEUTRAL/uBaseColor"))

        // Export while host == null (post GPU release)
        val snap = runBlocking {
            V2EvidenceExportCoordinator.captureRuntimeSnapshot(
                host = null,
                uiState = state,
                capturedPngs = emptyMap(),
                captureManifest = emptyMap(),
            )
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val zipRes = EvidenceZipExporterV2.exportImmutable(context, WaterLabTelemetryRecorder(), snap)
        ZipFile(zipRes.zipFile).use { zip ->
            val initDiagText = zip.getInputStream(zip.getEntry("04_RENDER_GRAPH/init_failure_diagnostics.json")!!)
                .bufferedReader().readText()
            val initDiag = JSONObject(initDiagText)
            assertTrue(initDiag.getString("failure_reason").contains("NEUTRAL/uBaseColor"))
            assertEquals("CONTEXT_READY", initDiag.getString("last_successful_stage"))
            assertEquals("NEUTRAL", initDiag.getString("failed_program"))
            assertEquals("UNIFORM_CONTRACT", initDiag.getString("shader_stage"))
            assertTrue(initDiag.has("shader_compile_status"))
            assertTrue(initDiag.has("program_link_status"))
            assertTrue(initDiag.has("missing_required_uniforms"))
            assertTrue(initDiag.has("optimized_out_uniforms"))
            assertTrue(initDiag.has("active_uniforms"))
            assertTrue(initDiag.has("uniform_type_mismatches"))
            assertTrue(initDiag.has("gl_error"))
            assertTrue(initDiag.has("context_generation"))
            assertTrue(initDiag.has("source_sha"))

            val errLog = zip.getInputStream(zip.getEntry("08_LOGS/error.log")!!).bufferedReader().readText()
            assertTrue(errLog.contains("NEUTRAL/uBaseColor"))
            assertFalse(errLog.contains("init failed at FAILED gl=0x0"))
        }
    }

    // ---------- P0-01 Surface Resize State Recovery ----------

    @Test
    fun `P0-01 1x1 placeholder holds WAITING_SURFACE_SIZE and runtime resize recovers cleanly without same-size regression`() {
        val renderer = WaterScene3DRenderer(WaterScene3D())
        renderer.programCompiler = allLinkedCompiler()
        renderer.uniformIntrospector = contractIntrospector(
            dropUniforms = mapOf(
                ShaderProgramId.NEUTRAL to setOf("uTime"),
                ShaderProgramId.WIREFRAME to setOf("uTime"),
                ShaderProgramId.VOLUMETRIC to setOf("uNear", "uFar", "uStrength"),
            ),
        )
        renderer.glErrorProvider = { GLES30.GL_NO_ERROR }
        renderer.glContextSetupHook = { renderer.seedDummyGpuHandlesForUnitTest() }
        renderer.testFboCreator = { w, h ->
            WaterGpuResourceManager.FboGpu(framebuffer = 10, colorTex = 11, depthTex = 12, depthRbo = 0, width = w, height = h, complete = true)
        }

        renderer.init()
        assertEquals(WaterScene3DRenderer.ReadyStage.WAITING_SURFACE_SIZE, renderer.readyStage)

        // 1x1 placeholder must NOT fail
        renderer.resize(1, 1)
        assertEquals(WaterScene3DRenderer.ReadyStage.WAITING_SURFACE_SIZE, renderer.readyStage)
        assertFalse(renderer.canRender)

        // Real size arrives -> FRAMEBUFFERS_READY & canRender
        renderer.resize(1080, 2400)
        assertEquals(WaterScene3DRenderer.ReadyStage.FRAMEBUFFERS_READY, renderer.readyStage)
        assertTrue(renderer.canRender)

        // Advance to RENDERER_READY cleanly (simulate first frame + PixelCopy verified + presented)
        val firstFrameField = WaterScene3DRenderer::class.java.getDeclaredField("firstValidFrameDrawn").apply { isAccessible = true }
        val readyStageField = WaterScene3DRenderer::class.java.getDeclaredField("readyStage").apply { isAccessible = true }
        firstFrameField.setBoolean(renderer, true)
        readyStageField.set(renderer, WaterScene3DRenderer.ReadyStage.FIRST_VALID_FRAME_SUBMITTED)
        renderer.markOutputVerified(WaterScene3DRenderer.OutputEvidenceLevel.SURFACE_OUTPUT_VERIFIED)
        renderer.markPresented()
        assertEquals(WaterScene3DRenderer.ReadyStage.RENDERER_READY, renderer.readyStage)

        // Duplicate same-size call must NOT regress RENDERER_READY
        renderer.resize(1080, 2400)
        assertEquals(WaterScene3DRenderer.ReadyStage.RENDERER_READY, renderer.readyStage)

        // Orientation / multi-window resize rebuilds FBO and resets cleanly to FRAMEBUFFERS_READY
        renderer.resize(2400, 1080)
        assertEquals(WaterScene3DRenderer.ReadyStage.FRAMEBUFFERS_READY, renderer.readyStage)
        assertTrue(renderer.canRender)
    }

    // ---------- P0-02 Evidence Snapshot Timing ----------

    @Test
    fun `P0-02 captureRuntimeSnapshot preserves Shot 05 coherent 6-layer report despite incomplete restored frame`() {
        val baseDiag = WaterScene3DRenderer(WaterScene3D()).diagnosticSnapshot().copy(
            generation = 3,
            firstFrameOutputVerified = true,
            readyStage = "RENDERER_READY",
            actualRendererPath = "TAB03_V2_GLES3",
            surfaceOutputGeneration = 2,
            staticResourceAuditStatus = "AUDIT_COMPLETE_NO_STATIC",
        )
        val shot05Layers = mapOf(
            "SURFACE_GEOMETRY" to true,
            "FLOOR_GEOMETRY" to true,
            "CAUSTICS" to true,
            "BUBBLES_3D" to true,
            "VOLUMETRIC_LIGHT" to true,
            "DEPTH_AWARE_COMPOSITE" to true,
            "surface_layer" to true,
            "floor_world_caustics_layer" to true,
            "water_body_scene_fbo" to true,
            "bubbles_3d_layer" to true,
            "volumetric_light_layer" to true,
            "depth_aware_composite" to true,
            "static_plate_sampled" to false,
            "audit_status" to "AUDIT_COMPLETE_NO_STATIC",
        )
        val shot05Png = makeScenePngBytes()
        val shot05Sha = sha256Hex(shot05Png)
        val shot05 = EvidenceCaptureController.ShotResult(
            spec = EvidenceCaptureController.ShotSpec("05_TAB03_V2_DEFAULT", "NEUTRAL"),
            png = shot05Png,
            status = "CAPTURED",
            sha256 = shot05Sha,
            width = 64,
            height = 64,
            hostInstanceId = 9L,
            contextGeneration = 3,
            surfaceGeneration = 2,
            frameId = 44L,
            executedPasses = WaterScene3DRenderer.CANONICAL_6_PASSES,
            independentLayerReport = shot05Layers,
            textureSourceReport = mapOf("static_background_image" to "NOT_SAMPLED", "audit_status" to "AUDIT_COMPLETE_NO_STATIC"),
            diagnostic = baseDiag,
            captureSource = "PIXELCOPY_SURFACE",
        )
        val vm = YujianBackgroundLabViewModel()
        vm.selectTab(WaterTabId.TAB03)
        vm.setStaticBackgroundMode(StaticBackgroundMode.STATIC_BACKGROUND_DISABLED)
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.INITIALIZING, 9L, 3, 2, 1, 1L, "init"))
        vm.onV2LifecycleEvent(V2ReadyEvent(V2LifecycleEvent.OUTPUT_VERIFIED, 9L, 3, 2, 2, 2L, "ok", diagnostic = baseDiag))

        val snap = runBlocking {
            V2EvidenceExportCoordinator.captureRuntimeSnapshot(
                host = null,
                uiState = vm.uiState.value,
                capturedPngs = mapOf("05_TAB03_V2_DEFAULT" to shot05.png!!),
                captureManifest = mapOf(
                    "shots" to listOf(
                        mapOf(
                            "name" to "05_TAB03_V2_DEFAULT",
                            "status" to "CAPTURED",
                            "host_instance_id" to 9L,
                            "context_generation" to 3,
                            "surface_generation" to 2,
                            "frame_id" to 44L,
                            "executed_passes" to shot05.executedPasses,
                            "capture_source" to "PIXELCOPY_SURFACE",
                            "sha256" to shot05Sha,
                        ),
                    ),
                ),
                pure3dShotResult = shot05,
            )
        }
        assertEquals(true, snap.independentLayerReport["SURFACE_GEOMETRY"])
        assertEquals(true, snap.independentLayerReport["DEPTH_AWARE_COMPOSITE"])
        assertEquals("NOT_SAMPLED", snap.textureSourceReport["static_background_image"])
        val g12 = EvidenceZipExporterV2.evaluateG12Gate(snap, v2Presented = true, validPure3dPng = true, pure3dInvalidReason = null)
        assertEquals("PENDING_REVIEW", g12.status)
    }

    // ---------- P0-03 & P0-04 Tests ----------

    @Test
    fun `P0-03 G12 rejects zero false positive metadata anomalies with FAILED`() {
        val png = makeScenePngBytes()
        val pngSha = sha256Hex(png)
        val diagOk = WaterScene3DRenderer(WaterScene3D()).diagnosticSnapshot().copy(
            generation = 2,
            surfaceOutputGeneration = 1,
            firstFrameOutputVerified = true,
            readyStage = "RENDERER_READY",
            actualRendererPath = "TAB03_V2_GLES3",
            glError = 0,
            staticResourceAuditStatus = "AUDIT_COMPLETE_NO_STATIC",
        )
        val layers = mapOf(
            "SURFACE_GEOMETRY" to true,
            "FLOOR_GEOMETRY" to true,
            "CAUSTICS" to true,
            "BUBBLES_3D" to true,
            "VOLUMETRIC_LIGHT" to true,
            "DEPTH_AWARE_COMPOSITE" to true,
            "surface_layer" to true,
            "floor_world_caustics_layer" to true,
            "water_body_scene_fbo" to true,
            "bubbles_3d_layer" to true,
            "volumetric_light_layer" to true,
            "depth_aware_composite" to true,
            "static_plate_sampled" to false,
            "audit_status" to "AUDIT_COMPLETE_NO_STATIC",
        )
        val baseSnap = EvidenceRuntimeSnapshot(
            contextGeneration = 2,
            surfaceGeneration = 1,
            frameId = 30L,
            timestampNanos = 100L,
            actualRenderer = "TAB03_V2_GLES3",
            readyStage = "RENDERER_READY",
            outputEvidenceLevel = "SURFACE_OUTPUT_VERIFIED",
            effectiveParameters = emptyMap(),
            seed = 1L,
            waveSeedPhase = 0f,
            sceneConfig = emptyMap(),
            opticalConfig = emptyMap(),
            cameraMatrices = emptyMap(),
            diagnostic = diagOk,
            profilerSnapshot = emptyMap(),
            qualityLabel = "Q0",
            qualityTransitions = emptyList(),
            gpuCapabilities = mapOf("gpu_vendor" to "Test"),
            capturedPngs = mapOf("05_TAB03_V2_DEFAULT" to png),
            captureManifest = mapOf(
                "shots" to listOf(
                    mapOf(
                        "name" to "05_TAB03_V2_DEFAULT",
                        "status" to "CAPTURED",
                        "host_instance_id" to 8L,
                        "context_generation" to 2,
                        "surface_generation" to 1,
                        "frame_id" to 30L,
                        "executed_passes" to WaterScene3DRenderer.CANONICAL_6_PASSES,
                        "capture_source" to "PIXELCOPY_SURFACE",
                        "sha256" to pngSha,
                    ),
                ),
            ),
            staticBackgroundMode = "STATIC_BACKGROUND_AUTO",
            staticBackgroundParticipation = "NONE_V2_EXCLUSIVE",
            v1HostMounted = false,
            independentLayerReport = layers,
            textureSourceReport = mapOf("static_background_image" to "NOT_SAMPLED", "audit_status" to "AUDIT_COMPLETE_NO_STATIC"),
            hostInstanceId = 8L,
        )

        // Baseline valid -> PENDING_REVIEW
        assertEquals("PENDING_REVIEW", EvidenceZipExporterV2.evaluateG12Gate(baseSnap, true, true, null).status)

        // 1. Non-zero glError in diagnostic -> FAILED
        val badGl = baseSnap.copy(diagnostic = diagOk.copy(glError = GLES30.GL_INVALID_OPERATION))
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(badGl, true, true, null).status)

        // 2. firstFrameOutputVerified == false -> FAILED
        val unverified = baseSnap.copy(diagnostic = diagOk.copy(firstFrameOutputVerified = false))
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(unverified, true, true, null).status)

        // 3. hostInstanceId <= 0 -> FAILED
        val badHost = baseSnap.copy(hostInstanceId = -1L)
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(badHost, true, true, null).status)

        // 4. Shot surface_generation mismatch -> FAILED
        val surfMismatch = baseSnap.copy(
            captureManifest = mapOf(
                "shots" to listOf(
                    mapOf(
                        "name" to "05_TAB03_V2_DEFAULT",
                        "status" to "CAPTURED",
                        "host_instance_id" to 8L,
                        "context_generation" to 2,
                        "surface_generation" to 99,
                        "frame_id" to 30L,
                        "executed_passes" to listOf("SURFACE_GEOMETRY"),
                    ),
                ),
            ),
        )
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(surfMismatch, true, true, null).status)

        // 5. Shot executed_passes missing SURFACE_GEOMETRY -> FAILED
        val blitOnly = baseSnap.copy(
            captureManifest = mapOf(
                "shots" to listOf(
                    mapOf(
                        "name" to "05_TAB03_V2_DEFAULT",
                        "status" to "CAPTURED",
                        "host_instance_id" to 8L,
                        "context_generation" to 2,
                        "surface_generation" to 1,
                        "frame_id" to 30L,
                        "executed_passes" to listOf("PRESENT_BLIT"),
                    ),
                ),
            ),
        )
        assertEquals("FAILED", EvidenceZipExporterV2.evaluateG12Gate(blitOnly, true, true, null).status)
    }

    @Test
    fun `P0-04 strict RenderMetadata validation rejects missing metadata wrong passes and gl errors`() {
        val png = makeScenePngBytes()
        val missing = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = null,
            profile = SurfaceOutputImageValidator.ValidationProfile.FULL_SCENE,
            requireLiveMetadata = true,
        )
        assertFalse(missing.valid)
        assertEquals("MISSING_RENDER_METADATA", missing.reason)

        val blitOnly = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = SurfaceOutputImageValidator.RenderMetadata(
                hostInstanceId = 1L,
                contextGeneration = 1,
                surfaceGeneration = 1,
                frameId = 5L,
                executedPasses = listOf("PRESENT_BLIT"),
            ),
            profile = SurfaceOutputImageValidator.ValidationProfile.FULL_SCENE,
            requireLiveMetadata = true,
        )
        assertFalse(blitOnly.valid)
        assertEquals("MISSING_PRIMARY_3D_SCENE_PASS", blitOnly.reason)

        val wireMissing = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = SurfaceOutputImageValidator.RenderMetadata(
                hostInstanceId = 1L,
                contextGeneration = 1,
                surfaceGeneration = 1,
                frameId = 5L,
                executedPasses = listOf("SURFACE_GEOMETRY"),
            ),
            profile = SurfaceOutputImageValidator.ValidationProfile.SPARSE_OR_LINE,
            requireLiveMetadata = true,
        )
        assertFalse(wireMissing.valid)
        assertEquals("MISSING_WIREFRAME_PASS_IN_METADATA", wireMissing.reason)

        val scatterMissing = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = SurfaceOutputImageValidator.RenderMetadata(
                hostInstanceId = 1L,
                contextGeneration = 1,
                surfaceGeneration = 1,
                frameId = 5L,
                executedPasses = listOf("SURFACE_GEOMETRY", "VOLUMETRIC_LIGHT"),
            ),
            profile = SurfaceOutputImageValidator.ValidationProfile.SCATTER_ONLY,
            requireLiveMetadata = true,
        )
        assertFalse(scatterMissing.valid)
        assertEquals("MISSING_VOLUMETRIC_SCATTER_PASSES_IN_METADATA", scatterMissing.reason)

        val failedStageMeta = SurfaceOutputImageValidator.validatePngBytes(
            pngBytes = png,
            metadata = SurfaceOutputImageValidator.RenderMetadata(
                hostInstanceId = 1L,
                contextGeneration = 1,
                surfaceGeneration = 1,
                frameId = 5L,
                executedPasses = listOf("SURFACE_GEOMETRY"),
                readyStage = "FAILED",
            ),
            profile = SurfaceOutputImageValidator.ValidationProfile.FULL_SCENE,
            requireLiveMetadata = true,
        )
        assertFalse(failedStageMeta.valid)
        assertTrue(failedStageMeta.reason.contains("RENDERER_IN_TERMINAL_STAGE"))
    }
}
