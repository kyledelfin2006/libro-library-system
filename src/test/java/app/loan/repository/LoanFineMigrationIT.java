package app.loan.repository;

import app.LibraryApplication;
import app.book.entity.Book;
import app.loan.entity.Loan;
import app.support.PostgresTestConfig;
import app.user.entity.User;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** PostgreSQL upgrade coverage for the V8 loan-fine columns and their state constraints. */
@ActiveProfiles("test")
@SpringBootTest(classes = LibraryApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@Import(PostgresTestConfig.class)
@ResourceLock("postgres")
class LoanFineMigrationIT {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private Flyway applicationFlyway;

    /** V8 keeps existing loans fine-free, validates the JPA mapping, and rejects inconsistent fine states. */
    @Test
    void v7ToV8KeepsLoansFineFreeAndEnforcesFineState() {
        String schema = "loan_v8_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        var source = Objects.requireNonNull(jdbc.getDataSource());
        var placeholders = applicationFlyway.getConfiguration().getPlaceholders();
        Flyway v7 = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .target(MigrationVersion.fromVersion("7")).placeholders(placeholders).load();
        Flyway v8 = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .target(MigrationVersion.fromVersion("8")).placeholders(placeholders).load();
        try {
            v7.migrate();
            jdbc.update("INSERT INTO " + schema + ".users "
                            + "(university_id, password_hash, first_name, last_name, email, user_role, student_course) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                    "2099-7777", "test-only-hash", "Sample", "Patron", "patron@example.test", "STUDENT", "IS");
            jdbc.update("INSERT INTO " + schema + ".books (title, author, genre, replacement_cost) "
                    + "VALUES ('Sample', 'Author', 'Test', 10.00)");
            // A late return made before fines existed.
            jdbc.update("INSERT INTO " + schema + ".loans (user_id, book_id, borrowed_at, due_at, status, returned_at) "
                    + "SELECT u.id, b.id, TIMESTAMP '2026-03-01 10:00', TIMESTAMP '2026-03-15 10:00', 'RETURNED', "
                    + "TIMESTAMP '2026-03-20 10:00' FROM " + schema + ".users u, " + schema + ".books b "
                    + "WHERE u.university_id = '2099-7777'");
            v8.migrate();

            // Existing history is kept and owes nothing.
            assertNull(jdbc.queryForObject("SELECT fine_amount FROM " + schema + ".loans", java.math.BigDecimal.class));

            // A settlement needs a positive fine and all three settlement fields together.
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE " + schema
                    + ".loans SET fine_settled_at = TIMESTAMP '2026-04-01 10:00', fine_settlement = 'PAID', "
                    + "fine_settled_by_user_id = user_id"));
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE " + schema
                    + ".loans SET fine_amount = 5.00, fine_settlement = 'PAID'"));
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("UPDATE " + schema
                    + ".loans SET fine_amount = -1.00"));
            jdbc.update("UPDATE " + schema + ".loans SET fine_amount = 5.00, fine_settled_at = "
                    + "TIMESTAMP '2026-04-01 10:00', fine_settlement = 'WAIVED', fine_settled_by_user_id = user_id");

            // An active loan can never carry a frozen fine.
            jdbc.update("INSERT INTO " + schema + ".books (title, author, genre, replacement_cost) "
                    + "VALUES ('Second', 'Author', 'Test', 10.00)");
            assertThrows(DataIntegrityViolationException.class, () -> jdbc.update("INSERT INTO " + schema
                    + ".loans (user_id, book_id, borrowed_at, due_at, status, fine_amount) "
                    + "SELECT u.id, b.id, TIMESTAMP '2026-05-01 10:00', TIMESTAMP '2026-05-15 10:00', 'ACTIVE', 5.00 "
                    + "FROM " + schema + ".users u, " + schema + ".books b WHERE b.title = 'Second' AND u.university_id = '2099-7777'"));
            assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM " + schema + ".loans", Integer.class));

            // Bring the upgraded schema to the latest version, as startup would, so Hibernate validates the current
            // mappings (including columns added after V8) against data that came through the V8 upgrade.
            Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                    .placeholders(placeholders).load().migrate();
            // Hibernate validation checks the Loan mapping, including the new columns, against the upgraded schema.
            var registry = new StandardServiceRegistryBuilder()
                    .applySetting("hibernate.connection.datasource", source)
                    .applySetting("hibernate.default_schema", schema)
                    .applySetting("hibernate.hbm2ddl.auto", "validate").build();
            try (var ignored = new MetadataSources(registry)
                    .addAnnotatedClass(Loan.class).addAnnotatedClass(Book.class).addAnnotatedClass(User.class)
                    .buildMetadata().buildSessionFactory()) {
                // Building the factory performs schema validation.
            } finally {
                StandardServiceRegistryBuilder.destroy(registry);
            }
        } finally {
            jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        }
    }
}
