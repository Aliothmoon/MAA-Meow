plugins {
    `kotlin-dsl`
}

kotlin {
    sourceSets.named("main") {
        kotlin.srcDir("../pack-format/src/main/kotlin")
    }
}

dependencies {
    compileOnly(libs.android.gradle.api)
}

gradlePlugin {
    plugins {
        register("resourcePack") {
            id = "com.aliothmoon.maameow.resource-pack"
            implementationClass = "com.aliothmoon.maameow.buildlogic.MaaResourcePackPlugin"
        }
        register("i18nVerify") {
            id = "com.aliothmoon.maameow.i18n-verify"
            implementationClass = "com.aliothmoon.maameow.buildlogic.I18nVerifyPlugin"
        }
    }
}
