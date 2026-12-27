plugins {
    id("org.jetbrains.kotlin.jvm")
    id("java-library")
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
    }
}
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

dependencies {
    api("com.google.code.gson:gson:2.13.2")
    testImplementation("junit:junit:4.13.2")
}

val testTmpDir = layout.buildDirectory.dir("tmp/junit")
tasks.test {
    maxHeapSize = "1g"
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    doFirst {
        val d = testTmpDir.get().asFile
        d.deleteRecursively(); d.mkdirs()
        systemProperty("java.io.tmpdir", d.absolutePath)
    }
    doLast { testTmpDir.get().asFile.deleteRecursively() }
}
