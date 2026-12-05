plugins {
  id("buildsrc.convention.kotlin-jvm")
  id("buildsrc.convention.publish")
  `java-test-fixtures`
  id("buildsrc.convention.postgres-tests")
}

description =
    "Akashic PostgreSQL backend over R2DBC: events, snapshots, checkpoints, subscription leases, subject keys"

dependencies {
  api(project(":akashic-core"))
  // SubjectKeyStorePostgres implements the akashic-crypto key store SPI.
  api(project(":akashic-crypto"))
  api(libs.exposedR2dbc)
  // PostgresNotifyListener takes an r2dbc ConnectionFactory.
  api(libs.r2dbcSpi)
  implementation(libs.kotlinxCoroutinesReactive)
  implementation(libs.exposedCore)
  implementation(libs.exposedKotlinDatetime)
  implementation(libs.liquibase)
  implementation(libs.postgresql)
  implementation(libs.r2dbcPostgresql)
  implementation(libs.kotlinLoggingJvm)

  testFixturesApi(testFixtures(project(":akashic-core")))
  testFixturesImplementation(libs.r2dbcPool)
  testFixturesImplementation(libs.junitJupiterApi)
  testImplementation(testFixtures(project(":akashic-crypto")))
}
