package org.tekfive.chalk.classification.model

import org.tekfive.ack.Ack
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Finds the model worker's Python files and identifies its manifest. */
object ModelWorkerFiles {
    private const val SCRIPT = "model_worker/model_worker.py"
    private const val MANIFEST = "model_worker/models.json"

    private val pythonRoot = Ack.string(
        "CLASSIFICATION_MODEL_PYTHON_ROOT",
        "src/main/python",
        description = "Directory that holds the model worker's Python files. A relative path starts at the " +
            "directory the application runs in.",
    )

    fun root(): Path {
        return Path.of(pythonRoot()).toAbsolutePath().normalize()
    }

    fun script(): Path {
        return root().resolve(SCRIPT)
    }

    /** The file that lists the models the worker may load. */
    fun manifest(): Path {
        return root().resolve(MANIFEST)
    }

    /**
     * The SHA-256, in hex, of the bytes of [manifest].
     *
     * @throws ModelUnavailable if the file cannot be read.
     */
    fun manifestDigest(manifest: Path = manifest()): String {
        val content = try {
            Files.readAllBytes(manifest)
        } catch (e: IOException) {
            throw ModelUnavailable("The model manifest cannot be read at $manifest.", e)
        }
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content))
    }
}
