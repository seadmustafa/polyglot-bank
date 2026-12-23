package io.github.seadmustafa.polyglotbank.payment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

/** Hexagonal rules: the domain is plain Java and never depends on frameworks or adapters. */
@AnalyzeClasses(
    packages = "io.github.seadmustafa.polyglotbank.payment",
    importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

  @ArchTest
  static final ArchRule domainIsFrameworkFree =
      noClasses()
          .that()
          .resideInAPackage("..domain..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              "org.springframework..", "jakarta.persistence..", "org.apache.kafka..", "java.sql..")
          .allowEmptyShould(true);

  @ArchTest
  static final ArchRule domainDoesNotReachOutwards =
      noClasses()
          .that()
          .resideInAPackage("..domain..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("..application..", "..adapter..")
          .allowEmptyShould(true);

  /** Use cases reach the database only through domain ports, never through SQL. */
  @ArchTest
  static final ArchRule applicationRunsNoSql =
      noClasses()
          .that()
          .resideInAPackage("..application..")
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage("java.sql..", "org.springframework.jdbc..")
          .allowEmptyShould(true);
}
