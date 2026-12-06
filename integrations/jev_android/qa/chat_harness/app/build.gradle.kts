plugins { id("com.android.application") }
android {
    namespace = "com.jev.qa.chat"
    compileSdk = 35
    defaultConfig {
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0-qa"
    }
    flavorDimensions += "surface"
    productFlavors {
        create("wechat") {
            dimension = "surface"
            applicationId = "com.tencent.mm"
            resValue("string", "qa_surface", "Synthetic WeChat")
        }
        create("qq") {
            dimension = "surface"
            applicationId = "com.tencent.mobileqq"
            resValue("string", "qa_surface", "Synthetic QQ")
        }
        create("taobao") {
            dimension = "surface"
            applicationId = "com.taobao.taobao"
            resValue("string", "qa_surface", "Synthetic Taobao")
        }
        create("douyin") {
            dimension = "surface"
            applicationId = "com.ss.android.ugc.aweme"
            resValue("string", "qa_surface", "Synthetic Douyin")
        }
    }
}
