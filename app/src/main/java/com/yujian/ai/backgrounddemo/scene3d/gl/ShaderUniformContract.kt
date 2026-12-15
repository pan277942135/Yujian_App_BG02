package com.yujian.ai.backgrounddemo.scene3d.gl

import android.opengl.GLES30

/**
 * R06-F P0-00: Explicit per-program uniform & GLSL contract definitions and runtime validation.
 *
 * Every one of the 7 real GLES3 shader programs owns an explicit contract separating:
 * - [UniformRequirement.REQUIRED_ACTIVE]: actively consumed in GLSL; missing (-1) or wrong type blocks init.
 * - [UniformRequirement.OPTIONAL_OPTIMIZED_OUT]: legally unused/stripped by the GLSL compiler
 *   (e.g., uTime in NEUTRAL/WIREFRAME where Gerstner reads uWaveMeta.y; uNear/uFar/uStrength in
 *   VOLUMETRIC where depth reconstructs via inverse VP and strength applies in composite);
 *   Location == -1 does NOT fail init, though if active its type is still verified.
 *
 * Also checks GLSL-vs-Kotlin contract consistency ([CONTRACT_MISMATCH]) and GL uniform type
 * ([TYPE_MISMATCH]) using glGetProgramiv / glGetActiveUniform / glGetUniformLocation.
 */
object ShaderUniformContract {

    enum class ShaderProgramId(val programName: String) {
        NEUTRAL("NEUTRAL"),
        SURFACE_OPTICS("SURFACE_OPTICS"),
        WORLD_CAUSTICS("WORLD_CAUSTICS"),
        WIREFRAME("WIREFRAME"),
        VOLUMETRIC("VOLUMETRIC"),
        COMPOSITE("COMPOSITE"),
        BUBBLES("BUBBLES"),
    }

    enum class UniformRequirement {
        REQUIRED_ACTIVE,
        OPTIONAL_OPTIMIZED_OUT,
    }

    enum class UniformClassification {
        REQUIRED_ACTIVE,
        OPTIONAL_OPTIMIZED_OUT,
        CONTRACT_MISMATCH,
        TYPE_MISMATCH,
    }

    enum class UniformGlType(val glType: Int, val glslTypeName: String) {
        FLOAT(GLES30.GL_FLOAT, "float"),
        VEC2(GLES30.GL_FLOAT_VEC2, "vec2"),
        VEC3(GLES30.GL_FLOAT_VEC3, "vec3"),
        VEC4(GLES30.GL_FLOAT_VEC4, "vec4"),
        INT(GLES30.GL_INT, "int"),
        MAT4(GLES30.GL_FLOAT_MAT4, "mat4"),
        SAMPLER_2D(GLES30.GL_SAMPLER_2D, "sampler2D");

        companion object {
            fun fromGlType(glType: Int): UniformGlType? = entries.find { it.glType == glType }

            fun fromGlslType(glslType: String): UniformGlType? = entries.find { it.glslTypeName == glslType }

            fun describeGlType(glType: Int): String =
                fromGlType(glType)?.glslTypeName ?: "gl_type_0x${Integer.toHexString(glType)}"
        }
    }

    data class UniformExpectation(
        val name: String,
        val type: UniformGlType,
        val requirement: UniformRequirement,
        val declaredInShader: Boolean = true,
    )

    data class ProgramContract(
        val programId: ShaderProgramId,
        val vertexSrc: String,
        val fragmentSrc: String,
        val expectations: List<UniformExpectation>,
    ) {
        private val byName: Map<String, UniformExpectation> = expectations.associateBy { it.name }

        fun isKnownOptional(name: String): Boolean =
            byName[name]?.requirement == UniformRequirement.OPTIONAL_OPTIMIZED_OUT

        fun isRequired(name: String): Boolean =
            byName[name]?.requirement == UniformRequirement.REQUIRED_ACTIVE

        fun expectationFor(name: String): UniformExpectation? = byName[name]
    }

    data class ActiveUniformInfo(
        val name: String,
        val size: Int,
        val glType: Int,
        val location: Int,
    ) {
        fun toMap(): Map<String, Any> = mapOf(
            "name" to name,
            "size" to size,
            "gl_type" to glType,
            "type_name" to UniformGlType.describeGlType(glType),
            "location" to location,
        )
    }

    data class ProgramCompileStatus(
        val programId: ShaderProgramId,
        val programHandle: Int,
        val failedStage: String, // NONE | VERTEX | FRAGMENT | LINK
        val vertexCompileStatus: Boolean,
        val vertexCompileLog: String,
        val fragmentCompileStatus: Boolean,
        val fragmentCompileLog: String,
        val programLinkStatus: Boolean,
        val programLinkLog: String,
        val glError: Int,
    ) {
        val ok: Boolean
            get() = programHandle != 0 && vertexCompileStatus && fragmentCompileStatus && programLinkStatus
    }

    data class UniformValidationReport(
        val valid: Boolean,
        val failureReason: String?,
        val failedProgram: String?,
        val missingRequiredUniforms: List<String>,
        val optimizedOutUniforms: List<String>,
        val activeUniforms: Map<String, List<ActiveUniformInfo>>,
        val uniformTypeMismatches: List<String>,
        val contractMismatches: List<String>,
        val allErrors: List<String>,
    )

    /**
     * Immutable init-failure snapshot frozen BEFORE transitioning to FAILED or releasing GPU
     * resources, so UI, ViewModel, and Evidence always retain the root cause.
     */
    data class InitFailureRecord(
        val failureReason: String,
        val lastSuccessfulStage: String,
        val failedProgram: String,
        val shaderStage: String,
        val shaderCompileStatus: Map<String, Boolean>,
        val shaderCompileLog: String,
        val programLinkStatus: Map<String, Boolean>,
        val programLinkLog: String,
        val missingRequiredUniforms: List<String>,
        val optimizedOutUniforms: List<String>,
        val activeUniforms: Map<String, List<ActiveUniformInfo>>,
        val uniformTypeMismatches: List<String>,
        val contractMismatches: List<String>,
        val glError: Int,
        val contextGeneration: Int,
        val sourceSha: String,
    ) {
        fun toJsonMap(): Map<String, Any> = mapOf(
            "failure_reason" to failureReason,
            "last_successful_stage" to lastSuccessfulStage,
            "failed_program" to failedProgram,
            "shader_stage" to shaderStage,
            "shader_compile_status" to shaderCompileStatus,
            "shader_compile_log" to shaderCompileLog,
            "program_link_status" to programLinkStatus,
            "program_link_log" to programLinkLog,
            "missing_required_uniforms" to missingRequiredUniforms,
            "optimized_out_uniforms" to optimizedOutUniforms,
            "active_uniforms" to activeUniforms.mapValues { (_, list) -> list.map { it.toMap() } },
            "uniform_type_mismatches" to uniformTypeMismatches,
            "contract_mismatches" to contractMismatches,
            "gl_error" to "0x${Integer.toHexString(glError)}",
            "gl_error_code" to glError,
            "context_generation" to contextGeneration,
            "source_sha" to sourceSha,
        )
    }

    interface GlProgramUniformIntrospector {
        fun getActiveUniforms(program: Int): List<ActiveUniformInfo>
        fun getUniformLocation(program: Int, name: String): Int
    }

    object GLES30ProgramUniformIntrospector : GlProgramUniformIntrospector {
        override fun getActiveUniforms(program: Int): List<ActiveUniformInfo> {
            if (program <= 0) return emptyList()
            val countArr = IntArray(1)
            GLES30.glGetProgramiv(program, GLES30.GL_ACTIVE_UNIFORMS, countArr, 0)
            val count = countArr[0].coerceAtLeast(0)
            val result = ArrayList<ActiveUniformInfo>(count)
            val sizeArr = IntArray(1)
            val typeArr = IntArray(1)
            for (i in 0 until count) {
                val rawName = GLES30.glGetActiveUniform(program, i, sizeArr, 0, typeArr, 0) ?: continue
                val cleanName = rawName.trim().removeSuffix("[0]")
                if (cleanName.isEmpty()) continue
                val loc = GLES30.glGetUniformLocation(program, cleanName)
                result.add(
                    ActiveUniformInfo(
                        name = cleanName,
                        size = sizeArr[0],
                        glType = typeArr[0],
                        location = loc,
                    ),
                )
            }
            return result
        }

        override fun getUniformLocation(program: Int, name: String): Int {
            if (program <= 0) return -1
            return GLES30.glGetUniformLocation(program, name)
        }
    }

    /** Authoritative uniform contracts for all 7 shader programs in [GLShaderSource]. */
    fun allProgramContracts(): List<ProgramContract> = listOf(
        ProgramContract(
            programId = ShaderProgramId.NEUTRAL,
            vertexSrc = GLShaderSource.SURFACE_VERTEX,
            fragmentSrc = GLShaderSource.DEPTH_FRAGMENT,
            expectations = listOf(
                req("uViewProj", UniformGlType.MAT4),
                req("uModel", UniformGlType.MAT4),
                req("uDeform", UniformGlType.INT),
                req("uWaveDir0", UniformGlType.VEC4),
                req("uWaveDir1", UniformGlType.VEC4),
                req("uWaveDir2", UniformGlType.VEC4),
                req("uWaveDir3", UniformGlType.VEC4),
                req("uWaveMeta", UniformGlType.VEC4),
                req("uDebugMode", UniformGlType.INT),
                req("uNear", UniformGlType.FLOAT),
                req("uFar", UniformGlType.FLOAT),
                req("uBaseColor", UniformGlType.VEC3),
                // Declared in SURFACE_VERTEX, unused by NEUTRAL (Gerstner reads uWaveMeta.y).
                opt("uTime", UniformGlType.FLOAT, declaredInShader = true),
                // Probed by shared bindWaveField helper; not declared in NEUTRAL shaders.
                opt("uWaveSpeedScale", UniformGlType.FLOAT, declaredInShader = false),
                opt("uWaveSeedPhase", UniformGlType.FLOAT, declaredInShader = false),
                opt("uWaveBaseY", UniformGlType.FLOAT, declaredInShader = false),
            ),
        ),
        ProgramContract(
            programId = ShaderProgramId.SURFACE_OPTICS,
            vertexSrc = GLShaderSource.SURFACE_VERTEX,
            fragmentSrc = GLShaderSource.SURFACE_OPTICS_FRAGMENT,
            expectations = listOf(
                req("uViewProj", UniformGlType.MAT4),
                req("uModel", UniformGlType.MAT4),
                req("uDeform", UniformGlType.INT),
                req("uWaveDir0", UniformGlType.VEC4),
                req("uWaveDir1", UniformGlType.VEC4),
                req("uWaveDir2", UniformGlType.VEC4),
                req("uWaveDir3", UniformGlType.VEC4),
                req("uWaveMeta", UniformGlType.VEC4),
                req("uTime", UniformGlType.FLOAT),
                req("uCameraPos", UniformGlType.VEC3),
                req("uLightDir", UniformGlType.VEC3),
                req("uLightColor", UniformGlType.VEC3),
                req("uLightIntensity", UniformGlType.FLOAT),
                req("uDetailNormal", UniformGlType.FLOAT),
                req("uFresnelStrength", UniformGlType.FLOAT),
                req("uRefractionStrength", UniformGlType.FLOAT),
                req("uSpecularStrength", UniformGlType.FLOAT),
                req("uSigmaA", UniformGlType.VEC3),
                req("uSigmaS", UniformGlType.VEC3),
                req("uClarity", UniformGlType.FLOAT),
                req("uWaterTint", UniformGlType.VEC3),
                req("uDebugMode", UniformGlType.INT),
                req("uNear", UniformGlType.FLOAT),
                req("uFar", UniformGlType.FLOAT),
                opt("uWaveSpeedScale", UniformGlType.FLOAT, declaredInShader = false),
                opt("uWaveSeedPhase", UniformGlType.FLOAT, declaredInShader = false),
                opt("uWaveBaseY", UniformGlType.FLOAT, declaredInShader = false),
            ),
        ),
        ProgramContract(
            programId = ShaderProgramId.WORLD_CAUSTICS,
            vertexSrc = GLShaderSource.SURFACE_VERTEX,
            fragmentSrc = GLShaderSource.WORLD_CAUSTICS_FRAGMENT,
            expectations = listOf(
                req("uViewProj", UniformGlType.MAT4),
                req("uModel", UniformGlType.MAT4),
                req("uDeform", UniformGlType.INT),
                req("uWaveDir0", UniformGlType.VEC4),
                req("uWaveDir1", UniformGlType.VEC4),
                req("uWaveDir2", UniformGlType.VEC4),
                req("uWaveDir3", UniformGlType.VEC4),
                req("uWaveMeta", UniformGlType.VEC4),
                req("uTime", UniformGlType.FLOAT),
                req("uLightDir", UniformGlType.VEC3),
                req("uCausticsStrength", UniformGlType.FLOAT),
                req("uCausticsFrequency", UniformGlType.FLOAT),
                req("uWaterTint", UniformGlType.VEC3),
                req("uDebugMode", UniformGlType.INT),
                req("uSigmaA", UniformGlType.VEC3),
                req("uSigmaS", UniformGlType.VEC3),
                req("uClarity", UniformGlType.FLOAT),
                req("uWaveBaseY", UniformGlType.FLOAT),
                req("uWaveSpeedScale", UniformGlType.FLOAT),
                req("uWaveSeedPhase", UniformGlType.FLOAT),
                opt("uNear", UniformGlType.FLOAT, declaredInShader = false),
                opt("uFar", UniformGlType.FLOAT, declaredInShader = false),
            ),
        ),
        ProgramContract(
            programId = ShaderProgramId.WIREFRAME,
            vertexSrc = GLShaderSource.SURFACE_VERTEX,
            fragmentSrc = GLShaderSource.SURFACE_EDGE_FRAGMENT,
            expectations = listOf(
                req("uViewProj", UniformGlType.MAT4),
                req("uModel", UniformGlType.MAT4),
                req("uDeform", UniformGlType.INT),
                req("uWaveDir0", UniformGlType.VEC4),
                req("uWaveDir1", UniformGlType.VEC4),
                req("uWaveDir2", UniformGlType.VEC4),
                req("uWaveDir3", UniformGlType.VEC4),
                req("uWaveMeta", UniformGlType.VEC4),
                // Declared in SURFACE_VERTEX, unused by WIREFRAME.
                opt("uTime", UniformGlType.FLOAT, declaredInShader = true),
                // Probed by shared bindWaveField / drawWireframe helpers.
                opt("uDebugMode", UniformGlType.INT, declaredInShader = false),
                opt("uWaveSpeedScale", UniformGlType.FLOAT, declaredInShader = false),
                opt("uWaveSeedPhase", UniformGlType.FLOAT, declaredInShader = false),
                opt("uWaveBaseY", UniformGlType.FLOAT, declaredInShader = false),
            ),
        ),
        ProgramContract(
            programId = ShaderProgramId.VOLUMETRIC,
            vertexSrc = GLShaderSource.FULLSCREEN_VERTEX,
            fragmentSrc = GLShaderSource.VOLUMETRIC_FRAGMENT,
            expectations = listOf(
                req("uSceneDepth", UniformGlType.SAMPLER_2D),
                req("uInvViewProj", UniformGlType.MAT4),
                req("uCameraPos", UniformGlType.VEC3),
                req("uLightDir", UniformGlType.VEC3),
                req("uLightColor", UniformGlType.VEC3),
                req("uTime", UniformGlType.FLOAT),
                req("uSteps", UniformGlType.INT),
                req("uSigmaA", UniformGlType.VEC3),
                req("uSigmaS", UniformGlType.VEC3),
                req("uWaveBaseY", UniformGlType.FLOAT),
                req("uFloorBaseY", UniformGlType.FLOAT),
                req("uWaveDir0", UniformGlType.VEC4),
                req("uWaveDir1", UniformGlType.VEC4),
                req("uWaveDir2", UniformGlType.VEC4),
                req("uWaveDir3", UniformGlType.VEC4),
                req("uWaveSpeedScale", UniformGlType.FLOAT),
                req("uWaveSeedPhase", UniformGlType.FLOAT),
                // Declared in VOLUMETRIC_FRAGMENT, unused in GLSL (invVP reconstructs depth, strength applied in composite).
                opt("uStrength", UniformGlType.FLOAT, declaredInShader = true),
                opt("uNear", UniformGlType.FLOAT, declaredInShader = true),
                opt("uFar", UniformGlType.FLOAT, declaredInShader = true),
                // Probed by shared bindWaveField helper.
                opt("uWaveMeta", UniformGlType.VEC4, declaredInShader = false),
            ),
        ),
        ProgramContract(
            programId = ShaderProgramId.COMPOSITE,
            vertexSrc = GLShaderSource.FULLSCREEN_VERTEX,
            fragmentSrc = GLShaderSource.COMPOSITE_FRAGMENT,
            expectations = listOf(
                req("uTexture", UniformGlType.SAMPLER_2D),
                req("uSceneDepth", UniformGlType.SAMPLER_2D),
                req("uIntensity", UniformGlType.FLOAT),
                req("uTexelSize", UniformGlType.VEC2),
                req("uNear", UniformGlType.FLOAT),
                req("uFar", UniformGlType.FLOAT),
            ),
        ),
        ProgramContract(
            programId = ShaderProgramId.BUBBLES,
            vertexSrc = GLShaderSource.BUBBLE_VERTEX,
            fragmentSrc = GLShaderSource.BUBBLE_FRAGMENT,
            expectations = listOf(
                req("uViewProj", UniformGlType.MAT4),
                req("uCameraRight", UniformGlType.VEC3),
                req("uCameraUp", UniformGlType.VEC3),
                req("uLightDir", UniformGlType.VEC3),
            ),
        ),
    )

    private fun req(name: String, type: UniformGlType) =
        UniformExpectation(name = name, type = type, requirement = UniformRequirement.REQUIRED_ACTIVE, declaredInShader = true)

    private fun opt(name: String, type: UniformGlType, declaredInShader: Boolean = true) =
        UniformExpectation(name = name, type = type, requirement = UniformRequirement.OPTIONAL_OPTIMIZED_OUT, declaredInShader = declaredInShader)

    /** Parse all `uniform <type> <name1>[, <name2>];` declarations from GLSL source. */
    fun parseGlslUniforms(glslSrc: String): Map<String, String> {
        val noBlockComments = glslSrc.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        val noLineComments = noBlockComments.replace(Regex("""//[^\n]*"""), "")
        val out = LinkedHashMap<String, String>()
        val declRegex = Regex("""\buniform\s+([A-Za-z0-9_]+)\s+([^;]+);""")
        declRegex.findAll(noLineComments).forEach { match ->
            val typeName = match.groupValues[1].trim()
            val namesPart = match.groupValues[2]
            namesPart.split(",").forEach { rawName ->
                val clean = rawName.trim().replace(Regex("""\[.*]"""), "")
                if (clean.isNotEmpty()) {
                    out[clean] = typeName
                }
            }
        }
        return out
    }

    /**
     * Validate all 7 program contracts against:
     * 1) Static GLSL declarations (catches CONTRACT_MISMATCH between GLSL and Kotlin contract)
     * 2) Real linked GL uniform introspection via [introspector] (catches missing REQUIRED_ACTIVE,
     *    records OPTIONAL_OPTIMIZED_OUT, and catches TYPE_MISMATCH).
     */
    fun validateContracts(
        programHandles: Map<ShaderProgramId, Int>,
        contracts: List<ProgramContract> = allProgramContracts(),
        introspector: GlProgramUniformIntrospector = GLES30ProgramUniformIntrospector,
    ): UniformValidationReport {
        val missingRequired = mutableListOf<String>()
        val optimizedOut = mutableListOf<String>()
        val activeUniforms = LinkedHashMap<String, List<ActiveUniformInfo>>()
        val typeMismatches = mutableListOf<String>()
        val contractMismatches = mutableListOf<String>()
        val allErrors = mutableListOf<String>()
        var firstFailedProgram: String? = null

        fun markFailedProgram(progName: String) {
            if (firstFailedProgram == null) firstFailedProgram = progName
        }

        contracts.forEach { contract ->
            val progName = contract.programId.programName
            val handle = programHandles[contract.programId] ?: 0
            if (handle <= 0) {
                markFailedProgram(progName)
                val msg = "$progName: program handle invalid ($handle)"
                contractMismatches.add(msg)
                allErrors.add(msg)
                activeUniforms[progName] = emptyList()
                return@forEach
            }

            // 1. Static GLSL vs Kotlin contract consistency check.
            val glslDeclared = LinkedHashMap<String, String>().apply {
                putAll(parseGlslUniforms(contract.vertexSrc))
                putAll(parseGlslUniforms(contract.fragmentSrc))
            }
            contract.expectations.filter { it.declaredInShader }.forEach { exp ->
                val glslType = glslDeclared[exp.name]
                if (glslType == null) {
                    markFailedProgram(progName)
                    val msg = "$progName/${exp.name}: CONTRACT_MISMATCH not declared in GLSL"
                    contractMismatches.add(msg)
                    allErrors.add(msg)
                } else if (glslType != exp.type.glslTypeName) {
                    markFailedProgram(progName)
                    val msg = "$progName/${exp.name}: TYPE_MISMATCH contract=${exp.type.glslTypeName} glsl=$glslType"
                    typeMismatches.add(msg)
                    allErrors.add(msg)
                }
            }
            glslDeclared.forEach { (glslName, glslType) ->
                val exp = contract.expectationFor(glslName)
                if (exp == null || !exp.declaredInShader) {
                    markFailedProgram(progName)
                    val msg = "$progName/$glslName($glslType): CONTRACT_MISMATCH undeclared in Kotlin contract"
                    contractMismatches.add(msg)
                    allErrors.add(msg)
                }
            }

            // 2. Runtime linked program uniform check (glGetProgramiv + glGetActiveUniform + glGetUniformLocation).
            val activeList = introspector.getActiveUniforms(handle)
            activeUniforms[progName] = activeList
            val activeByName = activeList.associateBy { it.name }

            contract.expectations.forEach { exp ->
                val active = activeByName[exp.name]
                val queriedLoc = introspector.getUniformLocation(handle, exp.name)
                when (exp.requirement) {
                    UniformRequirement.REQUIRED_ACTIVE -> {
                        if (queriedLoc < 0 || active == null || active.location < 0) {
                            markFailedProgram(progName)
                            val entry = "$progName/${exp.name}"
                            missingRequired.add(entry)
                            allErrors.add("$entry: REQUIRED_ACTIVE uniform missing (loc=$queriedLoc)")
                        } else if (active.glType != exp.type.glType) {
                            markFailedProgram(progName)
                            val entry = "$progName/${exp.name}: expected=${exp.type.glslTypeName} actual=${UniformGlType.describeGlType(active.glType)}"
                            typeMismatches.add(entry)
                            allErrors.add(entry)
                        }
                    }
                    UniformRequirement.OPTIONAL_OPTIMIZED_OUT -> {
                        if (queriedLoc < 0 || active == null || active.location < 0) {
                            if (exp.declaredInShader) {
                                optimizedOut.add("$progName/${exp.name}")
                            }
                        } else if (active.glType != exp.type.glType) {
                            markFailedProgram(progName)
                            val entry = "$progName/${exp.name}: expected=${exp.type.glslTypeName} actual=${UniformGlType.describeGlType(active.glType)}"
                            typeMismatches.add(entry)
                            allErrors.add(entry)
                        }
                    }
                }
            }

            // Any unexpected active uniform returned by the GL linker not in contract -> CONTRACT_MISMATCH.
            activeList.forEach { active ->
                if (contract.expectationFor(active.name) == null) {
                    markFailedProgram(progName)
                    val msg = "$progName/${active.name}: CONTRACT_MISMATCH active in GL program but absent from contract"
                    contractMismatches.add(msg)
                    allErrors.add(msg)
                }
            }
        }

        val valid = missingRequired.isEmpty() && typeMismatches.isEmpty() && contractMismatches.isEmpty()
        val reason = when {
            valid -> null
            contractMismatches.isNotEmpty() -> "UNIFORM_CONTRACT_MISMATCH: ${contractMismatches.first()}"
            typeMismatches.isNotEmpty() -> "UNIFORM_TYPE_MISMATCH: ${typeMismatches.first()}"
            missingRequired.isNotEmpty() -> "REQUIRED_UNIFORM_BINDING_CONTRACT_FAILED: ${missingRequired.first()}"
            else -> "UNIFORM_VALIDATION_FAILED"
        }

        return UniformValidationReport(
            valid = valid,
            failureReason = reason,
            failedProgram = firstFailedProgram,
            missingRequiredUniforms = missingRequired,
            optimizedOutUniforms = optimizedOut,
            activeUniforms = activeUniforms,
            uniformTypeMismatches = typeMismatches,
            contractMismatches = contractMismatches,
            allErrors = allErrors,
        )
    }
}
