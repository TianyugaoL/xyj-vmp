plugins {
    kotlin("jvm") version "2.1.20"
}

group = "cn.xingyeji"
version = "1.0-SNAPSHOT"

repositories {
    // 国内镜像优先，官方仓库兜底
    maven("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/")
    mavenCentral()
}

dependencies {
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}
kotlin {
    jvmToolchain(17)
}
