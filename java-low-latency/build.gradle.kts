plugins {
    java
    application
    id("com.gradleup.shadow") version "9.6.1"
	id("me.champeau.jmh") version "0.7.2"
}

group = "com.vampireteeth"
version = "0.0.1-SNAPSHOT"

val agronaJvmArgs = listOf(
    "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
    "--add-opens=java.base/java.nio=ALL-UNNAMED",
    "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
    "--add-exports=java.base/sun.misc=ALL-UNNAMED",
)

repositories {
    mavenCentral()
}

dependencies {
    // Core JMH dependencies
    jmh("org.openjdk.jmh:jmh-core:1.37")
    jmh("org.openjdk.jmh:jmh-generator-annprocess:1.37")

    // Implementation and test dependencies
    implementation("com.lmax:disruptor:4.0.0")
    implementation("org.agrona:agrona:2.6.1")
    implementation("net.openhft:affinity:3.23.3")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("org.assertj:assertj-core:3.27.7")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

jmh {
    jmhVersion.set("1.37")
	warmupIterations.set(5)
	iterations.set(5)
	fork.set(1)
    threads.set(1)
    timeUnit.set("ns")
	benchmarkMode.set (listOf(
        "AverageTime",
        "SampleTime"
    ))
	jvmArgs.set(listOf(
        "-XX:+UseZGC",
        "-XX:+AlwaysPreTouch",
        "--add-opens=java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-opens=java.base/java.nio=ALL-UNNAMED",
        "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
        "--add-exports=java.base/sun.misc=ALL-UNNAMED"
    ))
	// GC + JFR cover allocation and stacks without the stack profiler's periodic thread dumps
	// (which add thousands of VM operations and dominate allocation samples).
	profilers.set(listOf("gc", "jfr:dir=build/reports/jmh/jfr"))
	// Run a subset instead of every benchmark:
	//   ./gradlew jmh -PjmhInclude=PriceLevelBenchmark
	//   ./gradlew jmh -PjmhInclude=PriceLevelBenchmark.peekHeadOrderId
	//   ./gradlew jmh -PjmhInclude='PriceLevelBenchmark.(addOrder|removeHead)'
	// Comma-separate to select several; values are JMH regexes on the fully qualified name.
	includes.set(
		providers.gradleProperty("jmhInclude")
			.map { it.split(',').map(String::trim).filter(String::isNotEmpty) }
			.orElse(emptyList())
	)
}

// task to run the benchmark via command line
// tasks.register<JavaExec>("runBenchmark") {
//     group = "benchmark"
//     description = "Runs JMH benchmark via main method"
//     dependsOn(tasks.compileJava)
//     mainClass.set("com.vampireteeth.trading.MatchingEngineBenchmark")
//     classpath = sourceSets["jmh"].runtimeClasspath
//     jvmArgs = listOf(
//         "-XX:+UseZGC",
//         "-XX:+AlwaysPreTouch"
//     )
// }

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

application {
    mainClass = "com.vampireteeth.trading.Main"
}

tasks.shadowJar {
    archiveClassifier.set("")  // no "-all" suffix: this is the jar you run
    mergeServiceFiles()
}

// The plain (thin) jar must not claim the same file as shadowJar, otherwise the
// application distributions consume an output they do not depend on.
tasks.jar {
    archiveClassifier.set("thin")
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs(agronaJvmArgs)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs(agronaJvmArgs)
}