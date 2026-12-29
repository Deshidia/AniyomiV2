plugins {
    id("mihon.library")
    kotlin("android")
}

android {
    namespace = "eu.davidea.flexibleadapter"
}

dependencies {
    implementation(androidx.recyclerview)
}
