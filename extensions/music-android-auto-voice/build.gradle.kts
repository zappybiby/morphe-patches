import com.android.build.api.dsl.ApplicationExtension

val music = evaluationDependsOn(":extensions:music")
// The base Android Auto patch supplies these classes at runtime.
val musicClasses = tasks.register<Jar>("musicClassesJar") {
    from(music.tasks.named<JavaCompile>("compileReleaseJavaWithJavac").flatMap { it.destinationDirectory })
    archiveClassifier.set("music-classes")
}

dependencies {
    compileOnly(files(musicClasses.flatMap { it.archiveFile }))
    compileOnly(libs.annotation)
    compileOnly("com.google.guava:listenablefuture:1.0")
    compileOnly(libs.morphe.extensions.library)
    compileOnly(libs.protobuf.javalite)
    compileOnly(project(":extensions:shared:library"))
    compileOnly(project(":extensions:shared-youtube:library"))
}

configure<ApplicationExtension> {
    defaultConfig {
        minSdk = 26
    }
}
