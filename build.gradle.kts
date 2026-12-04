plugins {
    java
    application
}

group = "com.opc.jmeter.mcp"
version = "0.1.0"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

repositories {
    mavenCentral()
}

val jmeterVersion = "5.6.3"
val mcpSdkVersion = "1.0.0"

dependencies {
    // Official MCP Java SDK
    implementation(platform("io.modelcontextprotocol.sdk:mcp-bom:$mcpSdkVersion"))
    implementation("io.modelcontextprotocol.sdk:mcp")

    // Apache JMeter 5.6.3 core & protocol/component modules
    implementation("org.apache.jmeter:ApacheJMeter_core:$jmeterVersion") {
        exclude(group = "org.apache.jmeter", module = "bom")
    }
    implementation("org.apache.jmeter:ApacheJMeter_http:$jmeterVersion") {
        exclude(group = "org.apache.jmeter", module = "bom")
    }
    implementation("org.apache.jmeter:ApacheJMeter_components:$jmeterVersion") {
        exclude(group = "org.apache.jmeter", module = "bom")
    }
    implementation("org.apache.jmeter:ApacheJMeter_functions:$jmeterVersion") {
        exclude(group = "org.apache.jmeter", module = "bom")
    }
    implementation("org.apache.jmeter:ApacheJMeter_config:$jmeterVersion") {
        exclude(group = "org.apache.jmeter", module = "bom")
    }

    // JSON processing & commons-lang3 (used by JMeter 5.6.3 BasicCurlParser Pair API)
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.2")
    implementation("org.apache.commons:commons-lang3:3.14.0")

    // Logging: route everything to stderr/file, NEVER stdout (stdio MCP transport)
    implementation("org.apache.logging.log4j:log4j-slf4j2-impl:2.23.1")
    implementation("org.apache.logging.log4j:log4j-core:2.23.1")
    implementation("org.apache.logging.log4j:log4j-api:2.23.1")

    // Testing
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

configurations.all {
    exclude(group = "org.apache.logging.log4j", module = "log4j-slf4j-impl")
}

application {
    mainClass.set("com.opc.jmeter.mcp.JMeterMcpServerMain")
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Djava.awt.headless=true")
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
    jvmArgs("-Djava.awt.headless=true")
}

// Use wildcard classpath (lib/*) in start scripts so Windows cmd.exe never hits the 8191-char limit
tasks.named<CreateStartScripts>("startScripts") {
    doLast {
        windowsScript.writeText(
            windowsScript.readText().replace(
                Regex("set CLASSPATH=.*"),
                "set CLASSPATH=%APP_HOME%\\\\lib\\\\*"
            )
        )
        unixScript.writeText(
            unixScript.readText().replace(
                Regex("CLASSPATH=.*"),
                "CLASSPATH=\\\$APP_HOME/lib/*"
            )
        )
    }
}
