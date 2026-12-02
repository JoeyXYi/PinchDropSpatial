package com.pinchdrop.spatial

internal data class SceneSpec(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    private val hasMotionModel: Boolean = false,
) {
    val photoAssetPath = "scenes/$id/photo.jpg"
    val modelAssetPath = "scenes/$id/world.sog"
    val motionAssetPath = if (hasMotionModel) "scenes/$id/motion.sog" else null
}

internal object SceneCatalog {
    val entries = listOf(
        SceneSpec("00-autumn", "北京 · 银杏", "Beijing · Ginkgo"),
        SceneSpec("02-waterfall", "塞里雅兰瀑布", "Seljalandsfoss", hasMotionModel = true),
        SceneSpec("10-snow", "伊尔库茨克 · 粉色雪夜", "Irkutsk · Pink Snow at Night", hasMotionModel = true),
        SceneSpec("11-lake", "伊尔库茨克 · 湖畔", "Irkutsk · Snow by the Lake", hasMotionModel = true),
    )

    val default = entries.first()
}
