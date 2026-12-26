dependencies {
    implementation(project(":license-policy"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.1.1"))
    implementation("tools.jackson.core:jackson-databind")
    implementation(project(":core-api"))
    implementation(project(":extractors:common"))
}
