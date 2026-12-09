import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(keystorePropertiesFile.inputStream())
}

android {
    namespace = "org.audreyt.v2s.android.spike"
    compileSdk = 36

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    defaultConfig {
        applicationId = "org.audreyt.v2s.android"
        minSdk = 34
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Every API-34 device is 64-bit; shipping only 64-bit native libs
        // keeps the ONNX Runtime payload small without losing coverage.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.0")
    testImplementation("junit:junit:4.13.2")
}

abstract class VerifyManifestFootprint : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val mergedManifest: RegularFileProperty

    @TaskAction
    fun verify() {
        val file = mergedManifest.get().asFile
        val manifest = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(file)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val networkPermissions = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
        )
        val componentTags = setOf(
            "application", "activity", "activity-alias", "service", "receiver", "provider", "instrumentation",
        )
        val elements = manifest.getElementsByTagName("*")
        val violations = buildList {
            for (i in 0 until elements.length) {
                val element = elements.item(i) as Element
                val tag = element.tagName
                val name = element.getAttributeNS(androidNs, "name")
                if ((tag == "uses-permission" || tag.startsWith("uses-permission-sdk-")) &&
                    name in networkPermissions
                ) {
                    add("$tag $name")
                }
                if (tag in componentTags && name.startsWith("ai.onnxruntime.")) {
                    add("$tag $name")
                }
                if (tag == "activity-alias") {
                    val target = element.getAttributeNS(androidNs, "targetActivity")
                    if (target.startsWith("ai.onnxruntime.")) add("$tag $name targets $target")
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Forbidden entries in merged manifest $file:\n${violations.joinToString("\n")}",
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        val variantName = variant.name
        val suffix = variantName.replaceFirstChar { it.uppercaseChar() }
        val processManifest = "process${suffix}Manifest"
        val verifyFootprint = tasks.register<VerifyManifestFootprint>("verify${suffix}ManifestFootprint") {
            group = "verification"
            description = "Reject network permissions and ONNX Runtime components in the $variantName manifest."
            // AGP's public MERGED_MANIFEST artifact is the earlier process<Variant>MainManifest output.
            dependsOn(processManifest)
            mergedManifest.set(layout.buildDirectory.file(
                "intermediates/merged_manifests/$variantName/$processManifest/AndroidManifest.xml",
            ))
        }
        tasks.matching { it.name == "assemble$suffix" }.configureEach {
            dependsOn(verifyFootprint)
        }
    }
}
