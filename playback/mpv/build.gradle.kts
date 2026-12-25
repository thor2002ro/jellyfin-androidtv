plugins {
	alias(libs.plugins.android.library)
}

android {
	namespace = "org.jellyfin.playback.mpv"
	compileSdk {
		fromVersionCatalog(libs.versions.android.compileSdk)
	}
	ndkVersion = libs.versions.android.ndk.get()

	defaultConfig {
		minSdk = libs.versions.android.minSdk.get().toInt()
		consumerProguardFiles("consumer-rules.pro")
	}

	compileOptions {
		isCoreLibraryDesugaringEnabled = true
	}

	lint {
		lintConfig = file("$rootDir/android-lint.xml")
		abortOnError = false
	}

	testOptions.unitTests.all {
		it.useJUnitPlatform()
	}
}

dependencies {
	implementation(projects.playback.core)
	implementation(projects.playback.dovi)
	implementation(libs.libdovi.android)
	implementation(libs.androidx.core)
	implementation(libs.kotlinx.coroutines)
	api(libs.mpv.android.lib)
	implementation(libs.timber)
	implementation(libs.okhttp)
	coreLibraryDesugaring(libs.android.desugar)

	testImplementation(libs.kotest.runner.junit5)
	testImplementation(libs.kotest.assertions)
}
