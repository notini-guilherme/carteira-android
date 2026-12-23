plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "br.app.carteira"
    compileSdk = 36

    defaultConfig {
        applicationId = "br.app.carteira"
        minSdk = 29
        targetSdk = 36 // exigido pela Play Store para app novo desde 31/08/2026
        // o numero sobe sozinho a cada mudanca (1000 + quantidade de commits) e e o MESMO no APK do link e no pacote da loja:
        // assim um sempre atualiza por cima do outro, sem perder os dados
        versionCode = System.getenv("VERSAO_COD")?.toIntOrNull() ?: 1
        versionName = "4.5"
        // false = APK do link (completo, sem loja); true = pacote da Google Play (com gratis e assinatura)
        buildConfigField("boolean", "PLAY", "false")
    }

    signingConfigs {
        // Chave de TESTE fixa (app/debug.keystore): mantem a mesma assinatura em todas as compilacoes,
        // para o APK novo atualizar o antigo sem perder os dados. Para a Play Store, usar uma chave propria.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            // 4.4.1 (176): o APK publicado agora e a versao final (nao depuravel: ninguem le os dados pelo cabo USB),
            // assinada com a MESMA chave de sempre para continuar atualizando por cima sem perder os dados
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // pacote da Google Play (.aab): mesmo app, com PLAY = true, assinado com a chave propria (segredos do GitHub)
    val ks = System.getenv("STOX3_KS_FILE")
    if (!ks.isNullOrEmpty()) {
        signingConfigs.create("loja") {
            storeFile = file(ks)
            storePassword = System.getenv("KS_PASS")
            keyAlias = "stox3"
            keyPassword = System.getenv("KS_PASS")
        }
    }
    buildTypes.create("loja") {
        initWith(buildTypes.getByName("release"))
        matchingFallbacks += listOf("release")
        buildConfigField("boolean", "PLAY", "true")
        signingConfig = signingConfigs.findByName("loja")
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.work:work-runtime:2.9.1")
    // assinatura pela Google Play (so e ligada na versao da loja)
    implementation("com.android.billingclient:billing:8.0.0")
}
