package inc.`fun`.joyride.skydive

/**
 * Phase 2 model candidates (PHASE2-PLAN "Model decision"), pinned exactly.
 *
 * A model is identified by its Hugging Face file name, exact byte size and
 * SHA-256 (the LFS object hash, read from the repo's X-Linked-ETag on
 * Dec 18, 2026). The app downloads the file at runtime on first use and
 * refuses to load it unless size and checksum match the pin — a model is
 * never bundled into the APK and never fetched by CI.
 *
 * Licenses verified against each repo's LICENSE file on Dec 18, 2026:
 * Qwen2.5-1.5B-Instruct is Apache-2.0. Qwen2.5-3B-Instruct is NOT
 * Apache-2.0 — it ships under the Qwen Research License Agreement
 * (personal/research use; commercial use needs a separate license), which
 * is why the 1.5B is the default and the 3B is an explicit opt-in.
 */
data class ModelSpec(
    val id: String,
    val displayName: String,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val license: String,
)

object ModelCatalog {
    val QWEN_1_5B = ModelSpec(
        id = "qwen2.5-1.5b-instruct-q4_k_m",
        displayName = "Qwen2.5-1.5B Instruct (Q4_K_M, ~1.0 GB)",
        fileName = "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        url = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/main/" +
            "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        sizeBytes = 1_117_320_736L,
        sha256 = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e",
        license = "Apache-2.0",
    )

    val QWEN_3B = ModelSpec(
        id = "qwen2.5-3b-instruct-q4_k_m",
        displayName = "Qwen2.5-3B Instruct (Q4_K_M, ~2.0 GB)",
        fileName = "qwen2.5-3b-instruct-q4_k_m.gguf",
        url = "https://huggingface.co/Qwen/Qwen2.5-3B-Instruct-GGUF/resolve/main/" +
            "qwen2.5-3b-instruct-q4_k_m.gguf",
        sizeBytes = 2_104_932_768L,
        sha256 = "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
        license = "Qwen Research License Agreement (not Apache-2.0)",
    )

    val ALL: List<ModelSpec> = listOf(QWEN_1_5B, QWEN_3B)

    /** The planner used unless the user picks another: the Apache-2.0 1.5B. */
    val DEFAULT: ModelSpec = QWEN_1_5B

    fun byId(id: String?): ModelSpec? = ALL.firstOrNull { it.id == id }
}
