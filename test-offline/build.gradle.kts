// On the test runtime classpath of every module (root build.gradle.kts): no test reaches an outside host.
dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.junit.jupiter:junit-jupiter")
}
