rootProject.name = "ArabicStream-Extensions"

val disabled = listOf<String>()
rootDir.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
    if (!disabled.contains(dir.name) && File(dir, "build.gradle.kts").exists()) {
        include(dir.name)
    }
}
