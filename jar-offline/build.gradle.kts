// On the test runtime classpath of every module (root build.gradle.kts), and of svc-retire, svc-rebalance and svc-bff,
// which take it from GitHub Packages: no test reaches an outside host.
dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation("org.junit.jupiter:junit-jupiter-api")
    testImplementation("org.junit.jupiter:junit-jupiter")
}
