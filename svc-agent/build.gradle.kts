plugins {
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.sentry)
    alias(libs.plugins.git.properties)
    alias(libs.plugins.download)
    `maven-publish`
}

version = "0.1.1"

publishing {
    publications {
        create<MavenPublication>("agent") {
            artifactId = project.name
            groupId = "org.beancounter"
            version = project.version.toString()
            from(components["java"])
        }
    }
}

dependencies {
    implementation(platform(libs.spring.boot.dependencies))
    implementation(platform(libs.spring.cloud.dependencies))
    implementation(platform(libs.spring.ai.bom))
    // Note: Not using Spring AI MCP server, agent is a client
    implementation(platform(libs.otel.bom))
    implementation(project(":jar-common"))
    implementation(project(":jar-client"))
    implementation(project(":jar-auth"))
    implementation(libs.spring.boot.starter.web)
    implementation(libs.spring.boot.starter.logging)
    implementation(libs.spring.doc)
    implementation(libs.spring.doc.mvc)
    implementation(libs.spring.boot.starter.aop)
    implementation(libs.spring.boot.starter.security)
    implementation("org.springframework.security:spring-security-oauth2-resource-server")
    implementation("org.springframework.security:spring-security-oauth2-jose")
    implementation("org.springframework.security:spring-security-oauth2-client")
    implementation(libs.spring.boot.starter.actuator)
    implementation("de.codecentric:spring-boot-admin-starter-client:4.1.2")
    implementation(libs.spring.boot.starter.integration)
    // micrometer-tracing-bridge-otel comes via jar-common (api dep) so
    // Spring AI's `spring.ai.chat.client` / `gen_ai.*` observations
    // export to Sentry through the existing OTel agent.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation(libs.jackson.kotlin)
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation(libs.resilience4j.spring.boot3)
    // Reads the text layer of an uploaded card statement, and renders a scanned one for vision
    implementation(libs.pdfbox)
    implementation("com.opencsv:opencsv:5.12.0")
    // Spring AI for LLM integration
    implementation(libs.spring.ai.openai)
    implementation(libs.spring.ai.ollama)
    implementation(libs.spring.ai.anthropic)
    implementation(libs.spring.ai.deepseek)
    // Conversation history store (svc-agent's own `agent` database)
    implementation(libs.spring.boot.starter.data.jpa)
    implementation(libs.postgresql)
    // Boot 4.1 split Flyway auto-configuration into its own module; without it
    // flyway-core sits on the classpath and no migration ever runs.
    implementation("org.springframework.boot:spring-boot-flyway")
    implementation(libs.flyway.core)
    runtimeOnly(libs.flyway.postgresql)
    runtimeOnly("com.h2database:h2")
    // Note: Agent is an MCP client, not an MCP server
    
    compileOnly(libs.spring.boot.configuration.processor)
    
    testImplementation(libs.spring.boot.starter.test) {
        exclude(group = "org.apache.commons", module = "commons-lang3")
        exclude(group = "org.apache.commons", module = "commons-text")
    }
    testImplementation(platform(libs.otel.core.bom))
    // In-memory span exporter: the only way to prove LlmMetrics' attributes
    // reach an exported span rather than a noop one (they were reaching
    // neither in production — see LlmMetricsTest).
    testImplementation("io.opentelemetry:opentelemetry-sdk-testing")
    testImplementation("com.fasterxml.jackson.core:jackson-databind")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation(libs.mockito.kotlin)
    testImplementation("org.springframework.boot:spring-boot-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testImplementation(testFixtures(project(":jar-auth")))
}

springBoot {
    buildInfo()
}

gitProperties {
    failOnNoGitDirectory = false
}

tasks.named("bootBuildImage") {
    setProperty("imageName", "monowai/bc-agent")
}

tasks.named("sentryCollectSourcesJava") {
    mustRunAfter("formatKotlin")
}

val isCI = System.getenv("CI")?.toBoolean() ?: false

sentry {
    if (isCI) {
        includeSourceContext = true
        org = "monowai-developments-ltd"
        projectName = "agent"
        authToken = System.getenv("SENTRY_AUTH_TOKEN")
    }
}