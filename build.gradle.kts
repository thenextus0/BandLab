plugins {
    id("com.android.application") version "9.3.3" apply false
}

// -PshortBuildDir=C:/some/path : proje yolu Windows sınırına yakınsa çıktıları kısa bir yere al.
providers.gradleProperty("shortBuildDir").orNull?.let { base ->
    allprojects { layout.buildDirectory.set(file("$base/${project.name}")) }
}
