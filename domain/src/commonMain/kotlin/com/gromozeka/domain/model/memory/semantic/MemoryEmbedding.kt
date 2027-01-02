package com.gromozeka.domain.model.memory.semantic

/** A vector tagged with the runtime that defines its search space. */
data class MemoryEmbedding(val model: Model, val values: List<Float>) {
    init { model.requireVector(values) }

    data class Model(
        val configurationId: String,
        val connectionId: String,
        val providerModelId: String,
        val dimensions: Int,
    ) {
        init { require(dimensions in 1..4000) { "Manual memory search needs an embedding model with at most 4000 dimensions" } }

        fun requireVector(vector: List<Float>) {
            require(vector.size == dimensions && vector.all { it.isFinite() && it in -65_504f..65_504f } &&
                vector.any { kotlin.math.abs(it) >= 5.960465e-8f }) { "Invalid manual memory embedding" }
        }
    }
}
