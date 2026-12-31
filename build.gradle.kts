plugins {
	kotlin("jvm") version "1.9.25" // 혹은 사용중인 최신 버전 (2.x는 아직 베타일 수 있음)
	kotlin("plugin.spring") version "1.9.25"
	kotlin("plugin.jpa") version "1.9.25"
	id("org.springframework.boot") version "3.5.16"
	id("io.spring.dependency-management") version "1.1.7"
}

group = "com.ats"
version = "0.0.1-SNAPSHOT"

java {
	toolchain {
		// Java 25가 설치되어 있다면 유지, 없으면 21로 변경
		languageVersion = JavaLanguageVersion.of(21)
	}
}

// Spring Boot 3.5.16이 정한 버전에 알려진 취약점이 있어 올린다. Spring Boot를 올릴 때 더 높은 버전이 들어 있으면 지운다.
extra["tomcat.version"] = "10.1.63"
extra["jackson-bom.version"] = "2.21.10"
extra["httpclient5.version"] = "5.6.6"
extra["httpcore5.version"] = "5.4.4"
extra["commons-lang3.version"] = "3.18.0"
extra["log4j2.version"] = "2.25.6"

repositories {
	mavenCentral()
}

dependencies {
	// [중요] webmvc -> web으로 변경 (Tomcat 포함된 완전한 웹 스타터)
	implementation("org.springframework.boot:spring-boot-starter-web")

	// JPA
	implementation("org.springframework.boot:spring-boot-starter-data-jpa")

	// Kotlin 필수 모듈
	implementation("org.jetbrains.kotlin:kotlin-reflect")

	// [중요] Jackson 패키지명 수정 (tools.jackson -> com.fasterxml.jackson)
	implementation("com.fasterxml.jackson.module:jackson-module-kotlin")

	// Swagger
	implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:2.10.3")

	// 인증 (로그인 토큰 발급/검증)
	implementation("org.springframework.boot:spring-boot-starter-security")
	implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")

	// Validation
	implementation("org.springframework.boot:spring-boot-starter-validation")

	// CSV
	implementation("com.opencsv:opencsv:5.12.0")

	// MySQL
	runtimeOnly("com.mysql:mysql-connector-j")

	//Email
	implementation("org.springframework.boot:spring-boot-starter-mail")

	implementation("org.apache.httpcomponents.client5:httpclient5")
	// [필수] 코루틴 핵심 라이브러리 (launch, runBlocking, Dispatchers 등)
	implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")

	// [선택/권장] Spring과 코루틴을 매끄럽게 연결해주는 리액터 확장 (Spring Boot 사용 시 추천)
	implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")

	// Test
	testImplementation("org.springframework.boot:spring-boot-starter-test")
	testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
	testImplementation("org.springframework.security:spring-security-test")
	testImplementation("com.h2database:h2") // 테스트와 로컬 확인용. 운영 jar에는 들어가지 않는다.
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    implementation(kotlin("stdlib"))
}

// 배포 전 검사용 main(ConfigCheck)도 있으므로 서버의 main을 정해 둔다.
tasks.bootJar {
	mainClass.set("com.ats.server.AutomatedTradingSystemApiApplicationKt")
}
tasks.bootRun {
	mainClass.set("com.ats.server.AutomatedTradingSystemApiApplicationKt")
}

// -Pdemo를 붙이면 가짜 증권사와 지어낸 종목이 들어간 화면 확인용 서버를 띄운다.
tasks.bootTestRun {
	mainClass.set(if (project.hasProperty("demo")) "com.ats.server.DemoApplicationKt" else "com.ats.server.LocalH2ApplicationKt")
}

kotlin {
	compilerOptions {
		freeCompilerArgs.addAll("-Xjsr305=strict")
		// [수정] 명시적으로 JVM 타겟을 21로 지정하여 Java 설정과 맞춤
		jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
	}
}

// JPA Entity No-arg 생성자 자동 생성 설정
allOpen {
	annotation("jakarta.persistence.Entity")
	annotation("jakarta.persistence.MappedSuperclass")
	annotation("jakarta.persistence.Embeddable")
}

tasks.withType<Test> {
	useJUnitPlatform()
	// 개발자 PC의 application.yml(원격 DB, 실제 키)을 읽지 않도록 테스트 전용 설정만 사용한다.
	systemProperty("spring.config.location", "classpath:/ats-test.yml")
}

// build.gradle.kts 맨 아래에 추가
// 실행 불가능한 일반 jar(plain) 생성 끄기 -> Docker 빌드 시 파일 충돌 방지
tasks.getByName<Jar>("jar") {
	enabled = false
}