package com.pinchdrop.spatial

internal data class SceneSpec(
    val id: String,
    val titleZh: String,
    val titleEn: String,
    private val photoFileName: String = "photo.jpg",
    val splatPerformanceMode: Boolean = true,
) {
    val photoAssetPath = "scenes/$id/$photoFileName"
    val modelAssetPath = "scenes/$id/world.sog"
}

internal object SceneCatalog {
    val entries = listOf(
        SceneSpec("00-autumn", "北京 · 银杏", "Beijing · Ginkgo"),
        SceneSpec("02-waterfall", "塞里雅兰瀑布", "Seljalandsfoss"),
        SceneSpec("10-snow", "伊尔库茨克 · 粉色雪夜", "Irkutsk · Pink Snow at Night"),
        SceneSpec("11-lake", "伊尔库茨克 · 湖畔", "Irkutsk · Snow by the Lake"),
        SceneSpec(
            "12-pico-space-pro",
            "PICO Space Pro",
            "PICO Space Pro",
            photoFileName = "photo.png",
            splatPerformanceMode = false,
        ),
    )

    val default = entries.first()
}
