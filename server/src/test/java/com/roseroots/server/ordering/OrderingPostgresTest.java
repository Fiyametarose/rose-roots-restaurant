package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.roseroots.kitchen.model.Ticket;
import com.roseroots.kitchen.service.KitchenSync;
import com.roseroots.kitchen.service.http.LoopbackKitchenClient;
import com.roseroots.kitchen.screens.ConnectedAssistanceView;
import com.roseroots.kitchen.screens.ConnectedReviewsView;
import com.roseroots.kitchen.screens.OrderDetails;
import com.roseroots.server.ServerApplication;
import com.roseroots.admin.ManagerReviewsFixture;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Clock;
import java.util.Base64;
import java.util.HashSet;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import javafx.application.Platform;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.DialogPane;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.TextArea;
import javafx.scene.control.ComboBox;
import javafx.scene.control.TableView;
import javafx.stage.Stage;
import javafx.stage.Window;

import static com.roseroots.server.ordering.OrderingJson.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "ROSE_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class OrderingPostgresTest {
    private static final String DATABASE = System.getenv("ROSE_TEST_DB_URL");
    private static final String USER = System.getenv("ROSE_TEST_DB_USERNAME");
    private static final String PASSWORD = System.getenv("ROSE_TEST_DB_PASSWORD");
    private static final String SCHEMA = "rr_ordering_" + UUID.randomUUID().toString().replace("-", "");
    private static final UUID RESTAURANT = UUID.randomUUID();
    private static final UUID TABLE = UUID.randomUUID();
    private static final String MANAGER_PASSWORD = token();
    private static final String STAFF_TOKEN = token();
    private static final String CHEF_RAW = token();
    private static final String CHEF_PASSWORD = token();
    private static final String CHEF_TOKEN = "ks_" + token();
    private static final String PREP_TOKEN = "ks_" + token();
    private static final String HANDOFF_TOKEN = "ks_" + token();
    private static final UUID PREP_CHEF = UUID.randomUUID();
    private static ServletWebServerApplicationContext server;
    private static JdbcClient db;
    private static HttpClient client;
    private static boolean fxStarted;
    private static OrderingTls tls;

    @TempDir
    static Path media;

    @BeforeAll
    static void start() throws Exception {
        String url = DATABASE + (DATABASE.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
        Flyway.configure().dataSource(url, USER, PASSWORD).schemas(SCHEMA).target("5").load().migrate();
        try (var connection = DriverManager.getConnection(url, USER, PASSWORD);
             var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE restaurant_settings SET name = 'V5 historical branding' WHERE id = 1");
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        tls = OrderingTls.create(media);
        server = (ServletWebServerApplicationContext) new SpringApplicationBuilder(ServerApplication.class)
                .initializers(context -> {
                    var catalog = (org.springframework.context.support.GenericApplicationContext) context;
                    catalog.registerBean("testDarajaGateway", DarajaGateway.class,
                            () -> org.mockito.Mockito.mock(DarajaGateway.class), definition -> definition.setPrimary(true));
                }).run(
                "--spring.profiles.active=catalog,lan", "--server.address=127.0.0.1", "--server.port=0",
                "--ROSE_SERVER_KEY_STORE=" + tls.store().toUri(), "--ROSE_SERVER_KEY_STORE_PASSWORD=" + tls.password(),
                "--ROSE_DB_URL=" + url, "--ROSE_DB_USERNAME=" + USER, "--ROSE_DB_PASSWORD=" + PASSWORD,
                "--spring.flyway.schemas=" + SCHEMA, "--rose.catalog.currency=KES",
                "--rose.catalog.image-directory=" + media,
                "--rose.admin.manager.username=ordering-manager-test",
                "--rose.admin.manager.password-hash=" + new BCryptPasswordEncoder(4).encode(MANAGER_PASSWORD));
        db = server.getBean(JdbcClient.class);
        db.sql("INSERT INTO ordering_restaurant (id) VALUES (:id)").param("id", RESTAURANT).update();
        db.sql("INSERT INTO ordering_table (id, restaurant_id, display_number) VALUES (:id, :restaurant, '07')")
                .param("id", TABLE).param("restaurant", RESTAURANT).update();
        credential(STAFF_TOKEN, null, "KITCHEN");
        db.sql("""
                INSERT INTO staff_account (id,username,staff_role,credential_id)
                SELECT :id,'regression-prep-chef','CHEF',id FROM ordering_credential WHERE token_sha256=:hash
                """).param("id", PREP_CHEF).param("hash", digest(STAFF_TOKEN)).update();
        db.sql("""
                INSERT INTO kitchen_staff_session (token_sha256,staff_id,entry_credential_id,expires_at)
                SELECT :session,:id,id,now()+interval '10 minutes' FROM ordering_credential WHERE token_sha256=:hash
                """).param("id", PREP_CHEF).param("hash", digest(STAFF_TOKEN)).param("session", digest(PREP_TOKEN)).update();
        String waiterCredential = token();
        credential(waiterCredential, null, "KITCHEN");
        UUID waiter = UUID.randomUUID();
        db.sql("""
                INSERT INTO staff_account (id,username,staff_role,credential_id,available_until,waiter_all_tables,waiter_takeaway)
                SELECT :id,'regression-waiter','WAITER',id,now()+interval '8 hours',true,true FROM ordering_credential WHERE token_sha256=:hash
                """).param("id", waiter).param("hash", digest(waiterCredential)).update();
        db.sql("""
                INSERT INTO kitchen_staff_session (token_sha256,staff_id,entry_credential_id,expires_at)
                SELECT :session,:id,id,now()+interval '10 minutes' FROM ordering_credential WHERE token_sha256=:entry
                """).param("id", waiter).param("entry", digest(STAFF_TOKEN)).param("session", digest(HANDOFF_TOKEN)).update();
        credential(CHEF_RAW, null, "KITCHEN");
        db.sql("""
                INSERT INTO staff_account (id, username, staff_role, credential_id, kitchen_password_hash)
                SELECT :id,'regression-allergy-chef','CHEF',id,:password FROM ordering_credential WHERE token_sha256=:hash
                """).param("id", UUID.randomUUID()).param("hash", digest(CHEF_RAW))
                .param("password", new BCryptPasswordEncoder(4).encode(CHEF_PASSWORD)).update();
        db.sql("""
                INSERT INTO kitchen_staff_session (token_sha256,staff_id,entry_credential_id,expires_at)
                SELECT :session,s.id,s.credential_id,now()+interval '20 minutes' FROM staff_account s
                WHERE s.username='regression-allergy-chef'
                """).param("session", digest(CHEF_TOKEN)).update();
        client = HttpClient.newBuilder().sslContext(tls.trust()).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @AfterAll
    static void stop() throws Exception {
        if (fxStarted) Platform.exit();
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
        try (var connection = DriverManager.getConnection(DATABASE, USER, PASSWORD);
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    private static void restartServer() throws Exception {
        client.close();
        server.close();
        String url = DATABASE + (DATABASE.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA;
        server = (ServletWebServerApplicationContext) new SpringApplicationBuilder(ServerApplication.class)
                .initializers(context -> {
                    var catalog = (org.springframework.context.support.GenericApplicationContext) context;
                    catalog.registerBean("testDarajaGateway", DarajaGateway.class,
                            () -> org.mockito.Mockito.mock(DarajaGateway.class), definition -> definition.setPrimary(true));
                }).run(
                "--spring.profiles.active=catalog,lan", "--server.address=127.0.0.1", "--server.port=0",
                "--ROSE_SERVER_KEY_STORE=" + tls.store().toUri(), "--ROSE_SERVER_KEY_STORE_PASSWORD=" + tls.password(),
                "--ROSE_DB_URL=" + url, "--ROSE_DB_USERNAME=" + USER, "--ROSE_DB_PASSWORD=" + PASSWORD,
                "--spring.flyway.schemas=" + SCHEMA, "--rose.catalog.currency=KES",
                "--rose.catalog.image-directory=" + media,
                "--rose.admin.manager.username=ordering-manager-test",
                "--rose.admin.manager.password-hash=" + new BCryptPasswordEncoder(4).encode(MANAGER_PASSWORD));
        db = server.getBean(JdbcClient.class);
        client = HttpClient.newBuilder().sslContext(tls.trust()).connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Test
    void ordinaryItemsInAMixedOrderAdvanceWhileAnotherItemIsHeld() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        var mixed = draft(session, dish());
        ((ObjectNode) mixed.withArray("lines").get(0)).withObject("/allergy")
                .put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        mixed.withArray("lines").add(draft(session, dish()).at("/lines/0"));
        var quote = json(send(terminal, "POST", "/order-quotes", mixed, null), 200);
        var accepted = json(send(terminal, "POST", "/orders", submitBody(mixed, quote), UUID.randomUUID()), 201);
        String held = accepted.at("/lines/0/id").asText();
        String ordinary = accepted.at("/lines/1/id").asText();
        assertEquals("PENDING_ALLERGY_REVIEW", accepted.at("/lines/0/allergyReviewStatus").asText());
        assertEquals("NOT_REQUIRED", accepted.at("/lines/1/allergyReviewStatus").asText());
        patch(ordinary, "PREPARING", 1, 200);
        assertEquals("PREPARING", patch(ordinary, "READY", 2, 200).at("/order/status").asText());
        problem(send(PREP_TOKEN, "PATCH", itemPath(held), transition("PREPARING", 1), null), 409, "REVIEW_REQUIRED");
        assertEquals("READY", json(review(CHEF_TOKEN, held, "DECLINE", 1), 200).at("/order/status").asText());
    }

    @Test
    void migrationFromV27PreservesManagerClosureAndHistoricalReceipt() throws Exception {
        String schema = "rr_v27_" + UUID.randomUUID().toString().replace("-", "");
        String url = DATABASE + (DATABASE.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        try {
            Flyway.configure().dataSource(url, USER, PASSWORD).schemas(schema).target("27").load().migrate();
            try (var connection = DriverManager.getConnection(url, USER, PASSWORD);
                 var statement = connection.createStatement()) {
                statement.execute("""
                        INSERT INTO ordering_restaurant(id) VALUES ('26000000-0000-0000-0000-000000000001');
                        INSERT INTO ordering_terminal(id,restaurant_id)
                        VALUES ('26000000-0000-0000-0000-000000000002','26000000-0000-0000-0000-000000000001');
                        INSERT INTO dining_session(id,restaurant_id,terminal_id,mode,pickup_reference,created_at,expires_at,status,closed_at)
                        VALUES ('26000000-0000-0000-0000-000000000003','26000000-0000-0000-0000-000000000001',
                            '26000000-0000-0000-0000-000000000002','TAKEAWAY','P-26000000-0000-0000-0000-000000000003',now(),now()+interval '1 hour','CLOSED',now());
                        INSERT INTO ordering_quote(id,session_id,expires_at,draft,pricing)
                        VALUES ('26000000-0000-0000-0000-000000000004','26000000-0000-0000-0000-000000000003',
                            now()+interval '1 minute','{}','{}');
                        INSERT INTO accepted_order(id,session_id,quote_id,accepted_at,status,visit_allergy,subtotal_minor,payable_minor,delay_at)
                        VALUES ('26000000-0000-0000-0000-000000000005','26000000-0000-0000-0000-000000000003',
                            '26000000-0000-0000-0000-000000000004',now(),'COLLECTED','{}',49000,49000,now());
                        INSERT INTO payment_attempt(id,session_id,idempotency_key,method,status,bill_version,amount_minor,currency,snapshot)
                        VALUES ('26000000-0000-0000-0000-000000000006','26000000-0000-0000-0000-000000000003',
                            '26000000-0000-0000-0000-000000000007','CASH','SUCCEEDED',1,49000,'KES','{}');
                        INSERT INTO payment_receipt(id,session_id,payment_id,verified_at,receipt)
                        VALUES ('26000000-0000-0000-0000-000000000008','26000000-0000-0000-0000-000000000003',
                            '26000000-0000-0000-0000-000000000006',now(),'{"historical":true}');
                        INSERT INTO dining_session_closure(session_id,manager_username,bill_version,closed_at)
                        VALUES ('26000000-0000-0000-0000-000000000003','historical-manager',1,now());
                        """);
            }
            Flyway.configure().dataSource(url, USER, PASSWORD).schemas(schema).load().migrate();
            try (var connection = DriverManager.getConnection(url, USER, PASSWORD);
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("""
                        SELECT c.manager_username, c.terminal_credential_id, p.amount_minor,
                               r.receipt->>'historical', o.sequence, o.status, s.pickup_reference
                        FROM dining_session_closure c JOIN payment_attempt p USING (session_id)
                        JOIN payment_receipt r USING (session_id)
                        JOIN accepted_order o USING (session_id)
                        JOIN dining_session s ON s.id=c.session_id
                        """)) {
                assertTrue(result.next());
                assertEquals("historical-manager", result.getString(1));
                assertNull(result.getObject(2));
                assertEquals(49000, result.getLong(3));
                assertEquals("true", result.getString(4));
                assertEquals(1, result.getLong(5));
                assertEquals("COLLECTED", result.getString(6));
                assertEquals("P-26000000-0000-0000-0000-000000000003", result.getString(7));
                assertFalse(result.next());
            }
        } finally {
            try (var connection = DriverManager.getConnection(DATABASE, USER, PASSWORD);
                 var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void migrationFromV8RetainsPreviouslyPersistedOrdersAndAssistance() throws Exception {
        String schema = "rr_v8_" + UUID.randomUUID().toString().replace("-", "");
        String url = DATABASE + (DATABASE.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        try {
            Flyway.configure().dataSource(url, USER, PASSWORD).schemas(schema).target("8").load().migrate();
            try (var connection = DriverManager.getConnection(url, USER, PASSWORD);
                 var statement = connection.createStatement()) {
                statement.execute("""
                        INSERT INTO ordering_restaurant(id) VALUES ('10000000-0000-0000-0000-000000000001');
                        INSERT INTO ordering_terminal(id,restaurant_id)
                        VALUES ('10000000-0000-0000-0000-000000000002','10000000-0000-0000-0000-000000000001');
                        INSERT INTO dining_session(id,restaurant_id,terminal_id,mode,pickup_reference,created_at,expires_at,status)
                        VALUES ('10000000-0000-0000-0000-000000000003','10000000-0000-0000-0000-000000000001',
                            '10000000-0000-0000-0000-000000000002','TAKEAWAY','V8 pickup',now(),now()+interval '1 hour','OPEN');
                        INSERT INTO ordering_quote(id,session_id,expires_at,draft,pricing)
                        VALUES ('10000000-0000-0000-0000-000000000004','10000000-0000-0000-0000-000000000003',
                            now()+interval '1 minute','{}','{}');
                        INSERT INTO accepted_order(id,session_id,quote_id,accepted_at,status,visit_allergy,subtotal_minor,payable_minor,delay_at)
                        VALUES ('10000000-0000-0000-0000-000000000005','10000000-0000-0000-0000-000000000003',
                            '10000000-0000-0000-0000-000000000004',now(),'READY','{}',300,100,now());
                        INSERT INTO assistance_request(id,session_id,submission_key,input_sha256,type,note,status,version,submitted_at,updated_at)
                        VALUES ('10000000-0000-0000-0000-000000000006','10000000-0000-0000-0000-000000000003',
                            '10000000-0000-0000-0000-000000000007',decode(repeat('ab',32),'hex'),'OTHER','V8 request',
                            'ACKNOWLEDGED',2,now(),now());
                        """);
            }
            Flyway.configure().dataSource(url, USER, PASSWORD).schemas(schema).load().migrate();
            try (var connection = DriverManager.getConnection(url, USER, PASSWORD);
                 var statement = connection.createStatement();
                 var result = statement.executeQuery("""
                         SELECT o.status, o.subtotal_minor, o.payable_minor, a.note, a.status, a.version,
                                (SELECT count(*) FROM visit_review)
                         FROM accepted_order o JOIN assistance_request a ON a.session_id = o.session_id
                         """)) {
                assertTrue(result.next());
                assertEquals("READY", result.getString(1));
                assertEquals(300, result.getLong(2));
                assertEquals(100, result.getLong(3));
                assertEquals("V8 request", result.getString(4));
                assertEquals("ACKNOWLEDGED", result.getString(5));
                assertEquals(2, result.getLong(6));
                assertEquals(0, result.getLong(7));
                assertFalse(result.next());
            }
        } finally {
            try (var connection = DriverManager.getConnection(DATABASE, USER, PASSWORD);
                 var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void reviewsRequireRealHandoffAndEnforceScopeReplayAndPrivateManagerAudit() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        String path = "/sessions/" + session;
        assertFalse(get(terminal, path + "/review", 200).path("eligible").asBoolean());
        String order = submitNew(terminal, session, dish());
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        var input = object().put("rating", 1).put("comment", "The tea arrived cold.");
        input.putArray("topics").add("TEMPERATURE").add("AMBIENCE");
        UUID key = UUID.randomUUID();
        problem(send(terminal, "POST", path + "/reviews", input, key), 422, "REVIEW_NOT_ELIGIBLE");
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
        var eligible = get(terminal, path + "/review", 200);
        assertTrue(eligible.path("eligible").asBoolean());
        assertTrue(eligible.path("review").isNull(), "Skipping must not create a review or rating");
        problem(send(terminal(true), "GET", path + "/review", null, null), 404, "NOT_FOUND");
        problem(send(STAFF_TOKEN, "POST", path + "/reviews", input, key), 403, "FORBIDDEN");
        problem(send(terminal, "POST", path + "/reviews", object(), key), 422, "INVALID_SELECTION");
        var created = json(send(terminal, "POST", path + "/reviews", input, key), 201);
        String id = created.path("id").asText();
        assertEquals(created, json(send(terminal, "POST", path + "/reviews", input, key), 200));
        problem(send(terminal, "POST", path + "/reviews", input.deepCopy().put("rating", 2), key), 409, "IDEMPOTENCY_CONFLICT");
        problem(send(terminal, "POST", path + "/reviews", input, UUID.randomUUID()), 409, "REVIEW_ALREADY_EXISTS");
        assertEquals(created, get(terminal, path + "/review", 200).get("review"));
        var queue = get(STAFF_TOKEN, "/kitchen/reviews", 200).path("reviews");
        var row = java.util.stream.StreamSupport.stream(queue.spliterator(), false)
                .filter(entry -> entry.path("id").asText().equals(id)).findFirst().orElseThrow();
        assertEquals(1, row.path("rating").asInt());
        assertEquals(1, row.path("topics").size());
        assertFalse(row.has("sessionId"));
        assertFalse(row.has("internalResponse"));
        String route = "/admin/reviews/" + id + "/follow-up";
        var follow = object().put("followUp", "FOLLOWED_UP").put("internalResponse", "Private Manager note").put("expectedVersion", 1);
        assertEquals(403, send(STAFF_TOKEN, "PATCH", route, follow, null).statusCode());
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var headers = request(route, null).header("Content-Type", "application/json")
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(follow.toString()));
            assertEquals(403, manager.send(headers.build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            var update = request(route, null).header("Content-Type", "application/json").header("X-CSRF-TOKEN", csrf)
                    .method("PATCH", HttpRequest.BodyPublishers.ofString(follow.toString())).build();
            assertEquals(2, json(manager.send(update, HttpResponse.BodyHandlers.ofString()), 200).path("version").asLong());
            problem(manager.send(update, HttpResponse.BodyHandlers.ofString()), 409, "VERSION_CONFLICT");
            var page = json(manager.send(request("/admin/reviews?q=" + id, null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(1, page.at("/insights/negative").asLong());
            assertEquals("Private Manager note", page.at("/items/0/internalResponse").asText());
        }
        assertEquals(1L, db.sql("SELECT count(*) FROM review_follow_up_audit WHERE review_id = CAST(:id AS uuid)")
                .param("id", id).query(Long.class).single());
        assertFalse(get(STAFF_TOKEN, "/kitchen/reviews", 200).toString().contains("Private Manager note"));
    }

    @Test
    void foodFeedbackIsScopedToHandedOffAcceptedTargetsAndKeepsRestaurantMetricsSeparate() throws Exception {
        String customer = terminal(true);
        String session = session(customer, "DINE_IN", 201);
        UUID menu = dish();
        UUID otherMenu = dish();
        db.sql("UPDATE catalog_item SET name='Second dish' WHERE id=:id").param("id", otherMenu).update();
        var draft = draft(session, menu);
        draft.withArray("lines").add(draft(session, otherMenu).at("/lines/0"));
        var quote = json(send(customer, "POST", "/order-quotes", draft, null), 200);
        var accepted = json(send(customer, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
        String order = accepted.path("id").asText();
        String first = accepted.at("/lines/0/id").asText();
        String second = accepted.at("/lines/1/id").asText();
        String next = submitNew(customer, session, menu);
        String nextItem = get(customer, "/orders/" + next, 200).at("/lines/0/id").asText();
        String base = "/sessions/" + session + "/orders/";
        String firstReview = base + order + "/items/" + first + "/feedback";
        var body = object().put("rating", 1).put("comment", "Cold dish, please check");
        UUID key = UUID.randomUUID();
        problem(send(customer, "POST", firstReview, body, key), 422, "REVIEW_NOT_ELIGIBLE");
        patch(first, "PREPARING", 1, 200);
        problem(send(customer, "POST", firstReview, body, key), 422, "REVIEW_NOT_ELIGIBLE");
        patch(first, "READY", 2, 200);
        patch(second, "PREPARING", 1, 200);
        patch(second, "READY", 2, 200);
        problem(send(customer, "POST", firstReview, body, key), 422, "REVIEW_NOT_ELIGIBLE");
        long version = get(customer, "/orders/" + order, 200).path("version").asLong();
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", (int) version), null), 200);
        assertTrue(get(customer, "/orders/" + order, 200).path("feedbackEligible").asBoolean());
        problem(send(terminal(true), "POST", firstReview, body, key), 404, "NOT_FOUND");
        problem(send(customer, "POST", base + next + "/items/" + first + "/feedback", body, key), 404, "NOT_FOUND");
        problem(send(STAFF_TOKEN, "POST", firstReview, body, key), 403, "FORBIDDEN");
        problem(send(customer, "POST", firstReview, body.deepCopy().put("rating", 6), key), 400, "BAD_REQUEST");
        problem(send(customer, "POST", firstReview, body.deepCopy().put("comment", "A\u0007"), key), 400, "BAD_REQUEST");
        var bill = get(customer, "/sessions/" + session + "/bill", 200);
        long billVersion = db.sql("SELECT bill_version FROM dining_session WHERE id=CAST(:session AS uuid)")
                .param("session", session).query(Long.class).single();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> send(customer, "POST", firstReview, body, key));
            var two = workers.submit(() -> send(customer, "POST", firstReview, body, key));
            var statuses = java.util.stream.IntStream.of(one.get().statusCode(), two.get().statusCode()).sorted().toArray();
            assertArrayEquals(new int[]{200, 201}, statuses);
            assertEquals(parse(one.get().body()), parse(two.get().body()));
        }
        problem(send(customer, "POST", firstReview, body.deepCopy().put("rating", 3), key), 409, "IDEMPOTENCY_CONFLICT");
        problem(send(customer, "POST", firstReview, body, UUID.randomUUID()), 409, "REVIEW_ALREADY_EXISTS");
        json(send(customer, "POST", base + order + "/items/" + second + "/feedback", object().put("rating", 5), UUID.randomUUID()), 201);
        var orderReview = object().put("rating", 4).set("topics", array().add("ORDER_ACCURACY"));
        var orderRating = json(send(customer, "POST", base + order + "/feedback", orderReview, UUID.randomUUID()), 201);
        problem(send(customer, "POST", base + next + "/feedback", orderReview, UUID.randomUUID()), 422, "REVIEW_NOT_ELIGIBLE");
        var billAfterReview = get(customer, "/sessions/" + session + "/bill", 200);
        assertEquals(bill.path("totals"), billAfterReview.path("totals"));
        assertEquals(bill.path("orders"), billAfterReview.path("orders"));
        assertEquals(billVersion, db.sql("SELECT bill_version FROM dining_session WHERE id=CAST(:session AS uuid)")
                .param("session", session).query(Long.class).single());
        assertEquals(1, get(customer, "/orders/" + order, 200).at("/lines/0/feedbackRating").asInt());
        assertEquals(4, get(customer, "/orders/" + order, 200).path("feedbackRating").asInt());
        assertTrue(get(customer, "/orders/" + next, 200).path("feedbackRating").isNull());
        assertTrue(get(customer, "/sessions/" + session + "/review", 200).path("review").isNull());
        json(send(customer, "POST", "/sessions/" + session + "/reviews", object().put("rating", 3), UUID.randomUUID()), 201);
        patch(nextItem, "PREPARING", 1, 200);
        patch(nextItem, "READY", 2, 200);
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + next + "/handoff", transition("SERVED", 3), null), 200);
        db.sql("UPDATE catalog_item SET name='Renamed after service', archived=true WHERE id=:id").param("id", menu).update();
        json(send(customer, "POST", base + next + "/items/" + nextItem + "/feedback", object().put("rating", 3), UUID.randomUUID()), 201);
        String cancelled = submitNew(customer, session, dish());
        var line = get(customer, "/orders/" + cancelled, 200).at("/lines/0/id").asText();
        String cancelledPath = base + cancelled + "/items/" + line;
        json(send(customer, "POST", cancelledPath + "/cancel",
                object().put("expectedOrderVersion", 1).put("expectedItemVersion", 1), UUID.randomUUID()), 200);
        problem(send(customer, "POST", cancelledPath + "/feedback", body, UUID.randomUUID()), 422, "REVIEW_NOT_ELIGIBLE");
        problem(send(customer, "POST", base + cancelled + "/feedback", orderReview, UUID.randomUUID()), 422, "REVIEW_NOT_ELIGIBLE");
        var kitchen = get(STAFF_TOKEN, "/kitchen/food-feedback", 200).path("reviews");
        assertEquals(4, kitchen.size());
        assertFalse(kitchen.toString().contains("Renamed after service"));
        assertFalse(kitchen.get(0).has("sessionId"));
        assertFalse(kitchen.get(0).has("internalResponse"));
        problem(send(customer,"GET","/kitchen/food-feedback",null,null),403,"FORBIDDEN");
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var result = json(manager.send(request("/admin/food-feedback?type=DISH&dish=Test%20tea", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(2, result.path("reviews").size());
            assertEquals(2, result.at("/dishes/0/count").asLong());
            assertEquals(2, result.at("/dishes/0/average").asDouble());
            var reviewDate = java.time.Instant.parse(orderRating.path("submittedAt").asText())
                    .atZone(java.time.ZoneId.of("Africa/Nairobi")).toLocalDate();
            var ordersOnly = json(manager.send(request("/admin/food-feedback?type=ORDER&rating=4&from="
                            + reviewDate + "&to=" + reviewDate, null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(1, ordersOnly.path("reviews").size());
            assertEquals("ORDER", ordersOnly.at("/reviews/0/type").asText());
            assertTrue(ordersOnly.path("dishes").isEmpty());
        }
    }

    @Test
    void javaFxKitchenShowsUnratedAndNegativeFeedbackFromRealHttps() throws Exception {
        startFx();
        for (int index = 0; index < 2; index++) {
            String terminal = terminal(true);
            String session = session(terminal, "DINE_IN", 201);
            String order = submitNew(terminal, session, dish());
            String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
            patch(item, "PREPARING", 1, 200);
            patch(item, "READY", 2, 200);
            json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
            var draft = object().put("comment", index == 0 ? "Food was cold in the JavaFX test." : "Please review the preparation time.");
            draft.putArray("topics").add("PREPARATION_SPEED");
            if (index == 0) draft.put("rating", 1);
            json(send(terminal, "POST", "/sessions/" + session + "/reviews", draft, UUID.randomUUID()), 201);
        }
        var kitchen = LoopbackKitchenClient.create(server.getWebServer().getPort(), STAFF_TOKEN, tls.trust());
        var stage = fx(() -> {
            var root = new ConnectedReviewsView(kitchen);
            var window = new Stage();
            window.setScene(new Scene(root, 800, 550));
            window.show();
            root.refresh();
            return window;
        });
        try {
            var root = stage.getScene().getRoot();
            awaitKitchen(() -> uiText(root, "Food was cold in the JavaFX test.") && uiText(root, "Unrated"));
            assertTrue(uiText(root, "Average 1.0 / 5"));
        } finally {
            fx(() -> {
                ((ConnectedReviewsView) stage.getScene().getRoot()).stop();
                stage.close();
                return null;
            });
            kitchen.stop();
        }
    }

    @Test
    void javaFxManagerSavesFollowUpThroughTheProtectedHttpsRoute() throws Exception {
        startFx();
        String terminal = terminal(false);
        String session = session(terminal, "TAKEAWAY", 201);
        String order = submitNew(terminal, session, dish());
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("COLLECTED", 3), null), 200);
        var input = object().put("rating", 2).put("comment", "Follow-up fixture feedback");
        String id = json(send(terminal, "POST", "/sessions/" + session + "/reviews", input, UUID.randomUUID()), 201)
                .path("id").asText();
        var manager = new ManagerReviewsFixture("https://127.0.0.1:" + server.getWebServer().getPort(), tls.trust(),
                "ordering-manager-test", MANAGER_PASSWORD);
        var window = fx(() -> {
            var stage = new Stage();
            stage.setScene(new Scene(manager.view(), 900, 720));
            stage.show();
            return stage;
        });
        try {
            var root = window.getScene().getRoot();
            awaitKitchen(() -> uiText(root, "Connected to shared reviews."));
            fx(() -> {
                var table = (TableView<?>) root.lookup(".table-view");
                int index = -1;
                for (int i = 0; i < table.getItems().size(); i++) {
                    if (table.getItems().get(i).toString().contains(id)) index = i;
                }
                assertTrue(index >= 0);
                table.getSelectionModel().select(index);
                button(root, "View review").fire();
                ((ComboBox<?>) root.lookup(".combo-box")).getSelectionModel().select(1);
                ((TextArea) root.lookup(".text-area")).setText("Confirmed the preparation issue with the shift.");
                button(root, "Save follow-up").fire();
                return null;
            });
            awaitKitchen(() -> db.sql("""
                    SELECT count(*) FROM review_follow_up_audit
                    WHERE review_id = CAST(:id AS uuid) AND to_state = 'FOLLOWED_UP'
                    """).param("id", id).query(Long.class).single() == 1);
            assertTrue(uiText(root, "Management Follow-up"));
        } finally {
            fx(() -> { window.close(); return null; });
        }
    }

    private static void managerLogin(HttpClient manager) throws Exception {
        managerLogin(manager, "ordering-manager-test", MANAGER_PASSWORD);
    }

    private static void managerLogin(HttpClient manager, String username, String password) throws Exception {
        var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString());
        String form = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8) + "&password="
                + URLEncoder.encode(password, StandardCharsets.UTF_8);
        var login = request("/admin/login", null).header("X-CSRF-TOKEN", csrf.body())
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        assertEquals(204, manager.send(login, HttpResponse.BodyHandlers.ofString()).statusCode());
    }

    @Test
    void managerProvisionsIndividualStaffAndDisablesExistingCredentialsAndSessions() throws Exception {
        try (var bootstrap = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build();
             var individual = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(bootstrap);
            var csrf = bootstrap.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String chefPassword = token();
            String chef = kitchenAccount(bootstrap, csrf, "integration-chef", "CHEF", chefPassword);
            String chefPath = "/" + chef;
            String workstation = issueWorkstation(bootstrap, csrf, "Lifecycle workstation").path("bearerToken").asText();
            String legacy = token();
            db.sql("UPDATE ordering_credential SET token_sha256=:hash WHERE id=(SELECT credential_id FROM staff_account WHERE id=CAST(:id AS uuid))")
                    .param("hash", digest(legacy)).param("id", chef).update();
            get(legacy, "/kitchen/orders", 200);
            var signIn = json(send(workstation, "POST", "/kitchen/staff-session",
                    object().put("username", "integration-chef").put("password", chefPassword), null), 201);
            assertTrue(signIn.path("allergyReviewer").asBoolean());
            String personal = signIn.path("sessionToken").asText();
            String terminal = terminal(true);
            String orderSession = session(terminal, "DINE_IN", 201);
            var held = draft(orderSession, dish());
            held.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
            var quote = json(send(terminal, "POST", "/order-quotes", held, null), 200);
            String item = json(send(terminal, "POST", "/orders", submitBody(held, quote), UUID.randomUUID()), 201)
                    .at("/lines/0/id").asText();
            problem(review(legacy, item, "APPROVE", 1), 403, "FORBIDDEN");
            problem(review(workstation, item, "APPROVE", 1), 403, "FORBIDDEN");
            json(review(personal, item, "DECLINE", 1), 200);
            assertEquals(UUID.fromString(chef), db.sql("""
                    SELECT reviewer_staff_id FROM order_item_allergy_review WHERE item_id=CAST(:item AS uuid)
                    """).param("item", item).query(UUID.class).single());

            var off = object().put("state", "DEACTIVATED").put("expectedVersion", 1);
            assertEquals(2, staffWrite(bootstrap, csrf, "PATCH", chefPath, off, 200).path("version").asInt());
            staffWrite(bootstrap, csrf, "PATCH", chefPath, off, 409);
            problem(review(personal, item, "APPROVE", 2), 401, "UNAUTHENTICATED");
            problem(send(legacy, "GET", "/kitchen/orders", null, null), 401, "UNAUTHENTICATED");
            assertEquals("ARCHIVED", staffWrite(bootstrap, csrf, "PATCH", chefPath,
                    object().put("state", "ARCHIVED").put("expectedVersion", 2), 200).path("state").asText());
            assertEquals("integration-chef", db.sql("""
                    SELECT s.username FROM order_item_allergy_review r JOIN staff_account s ON s.id=r.reviewer_staff_id
                    WHERE r.item_id=CAST(:item AS uuid) AND s.archived_at IS NOT NULL
                    """).param("item", item).query(String.class).single());
            String order = db.sql("SELECT order_id::text FROM accepted_order_item WHERE id=CAST(:item AS uuid)")
                    .param("item", item).query(String.class).single();
            var managerDetail = json(bootstrap.send(request("/admin/orders/" + order, null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals("integration-chef", managerDetail.at("/items/0/allergyDecline/chef").asText());
            assertEquals("Private fixture reason", managerDetail.at("/items/0/allergyDecline/reason").asText());
            assertEquals(2, managerDetail.at("/items/0/allergyDecline/itemVersion").asInt());
            staffWrite(bootstrap, csrf, "PATCH", chefPath, object().put("state", "ACTIVE").put("expectedVersion", 3)
                    .put("password", token()), 409);
            assertTrue(staffWrite(bootstrap, csrf, "PATCH", chefPath, object().put("state", "DEACTIVATED")
                    .put("expectedVersion", 3), 200).path("needsPasswordSetup").asBoolean());
            staffWrite(bootstrap, csrf, "PATCH", chefPath, object().put("state", "ACTIVE").put("expectedVersion", 4), 409);
            staffWrite(bootstrap, csrf, "PATCH", chefPath, object().put("state", "ACTIVE")
                    .put("expectedVersion", 4).put("password", chefPassword), 400);
            String newPassword = token();
            staffWrite(bootstrap, csrf, "PATCH", chefPath, object().put("state", "ACTIVE")
                    .put("expectedVersion", 4).put("password", newPassword), 200);
            problem(send(legacy, "GET", "/kitchen/orders", null, null), 401, "UNAUTHENTICATED");
            problem(send(personal, "GET", "/kitchen/orders", null, null), 401, "UNAUTHENTICATED");
            problem(send(workstation, "POST", "/kitchen/staff-session",
                    object().put("username", "integration-chef").put("password", chefPassword), null), 401, "UNAUTHENTICATED");
            get(kitchenSignIn(workstation, "integration-chef", newPassword), "/kitchen/orders", 200);
            assertEquals(java.util.List.of("ACTIVE>DEACTIVATED", "DEACTIVATED>ARCHIVED",
                            "ARCHIVED>DEACTIVATED", "DEACTIVATED>ACTIVE"),
                    db.sql("""
                            SELECT previous_state || '>' || new_state FROM staff_account_audit
                            WHERE account_id=CAST(:id AS uuid) AND previous_state IS NOT NULL
                                AND manager_username='ordering-manager-test' AND recorded_at IS NOT NULL ORDER BY version
                            """).param("id", chef).query(String.class).list());

            String password = token();
            String manager = kitchenAccount(bootstrap, csrf, "integration-manager", "MANAGER", password);
            managerLogin(individual, "integration-manager", password);
            String ownCsrf = individual.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            staffWrite(individual, ownCsrf, "PATCH", "/" + manager, off, 409);
            assertEquals(200, individual.send(request("/admin/staff", null).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            staffWrite(bootstrap, csrf, "PATCH", "/" + manager, off, 200);
            assertEquals(403, individual.send(request("/admin/staff", null).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            String replacement = token();
            staffWrite(bootstrap, csrf, "PATCH", "/" + manager, object().put("state", "ACTIVE")
                    .put("expectedVersion", 2).put("password", replacement), 200);
            assertEquals(403, individual.send(request("/admin/staff", null).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            try (var fresh = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
                managerLogin(fresh, "integration-manager", replacement);
                assertEquals(200, fresh.send(request("/admin/staff", null).GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode());
            }
        }
    }

    private static JsonNode staffWrite(HttpClient manager, String csrf, String method, String suffix,
                                       JsonNode body, int expected) throws Exception {
        var call = request("/admin/staff" + suffix, null).header("X-CSRF-TOKEN", csrf)
                .header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body.toString()));
        return json(manager.send(call.build(), HttpResponse.BodyHandlers.ofString()), expected);
    }

    @Test
    void supervisorAndManagerAuditPriorityWithoutReleasingAllergyHolds() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        ObjectNode input = draft(session, dish());
        input.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var quote = json(send(terminal, "POST", "/order-quotes", input, null), 200);
        var accepted = json(send(terminal, "POST", "/orders", submitBody(input, quote), UUID.randomUUID()), 201);
        String order = accepted.path("id").asText();
        String item = accepted.at("/lines/0/id").asText();
        String path = "/kitchen/orders/" + order;
        var rush = object().put("priority", "RUSH").put("reason", "Service recovery").put("expectedVersion", 1);
        problem(send(CHEF_TOKEN, "POST", path + "/rush", rush, null), 403, "FORBIDDEN");
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String password = token();
            kitchenAccount(manager, csrf, "priority-supervisor", "SUPERVISOR", password);
            String supervisor = kitchenSignIn(STAFF_TOKEN, "priority-supervisor", password);
            assertEquals("RUSH", json(send(supervisor, "POST", path + "/rush", rush, null), 200).path("priority").asText());
            problem(send(supervisor, "POST", path + "/rush", rush, null), 409, "VERSION_CONFLICT");
            problem(send(supervisor, "PATCH", "/kitchen/items/" + item + "/status", transition("PREPARING", 1), null),
                    403, "FORBIDDEN");
            problem(send(PREP_TOKEN, "PATCH", itemPath(item), transition("PREPARING", 1), null),
                    409, "REVIEW_REQUIRED");
            String beforeDelay = db.sql("SELECT accepted_at::text || '/' || coalesce(delay_at::text,'') FROM accepted_order WHERE id=CAST(:id AS uuid)")
                    .param("id", order).query(String.class).single();
            var delay = object().put("delayed", true).put("reason", "Station paused").put("expectedVersion", 2);
            assertTrue(json(send(supervisor, "POST", path + "/delayed", delay, null), 200).path("delayed").asBoolean());
            var remove = request("/admin/orders/" + order + "/delayed", null).header("X-CSRF-TOKEN", csrf)
                    .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(
                            delay.put("delayed", false).put("expectedVersion", 3).toString())).build();
            assertFalse(json(manager.send(remove, HttpResponse.BodyHandlers.ofString()), 200).path("delayed").asBoolean());
            assertEquals(beforeDelay, db.sql("SELECT accepted_at::text || '/' || coalesce(delay_at::text,'') FROM accepted_order WHERE id=CAST(:id AS uuid)")
                    .param("id", order).query(String.class).single());
            problem(send(CHEF_TOKEN, "GET", path + "/audit", null, null), 403, "FORBIDDEN");
            problem(send(HANDOFF_TOKEN, "GET", path + "/audit", null, null), 403, "FORBIDDEN");
            var scoped = get(supervisor, path + "/audit", 200);
            assertEquals(3, scoped.path("events").size());
            assertEquals("ON", scoped.at("/events/0/before").asText());
            assertEquals("OFF", scoped.at("/events/0/after").asText());
            assertEquals("priority-supervisor", scoped.at("/events/1/actor").asText());
            assertEquals("SUPERVISOR", scoped.at("/events/1/role").asText());
            assertTrue(scoped.at("/events/1/at").asText().endsWith("Z"));
            assertTrue(scoped.at("/events/1/detail").isNull());
            var audit = json(manager.send(request("/admin/orders/" + order + "/audit", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals("Station paused", audit.at("/events/1/detail").asText());
            var managerQueue = json(manager.send(request("/admin/kitchen/priority", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            var priorityTicket = managerQueue.path("tickets").valueStream()
                    .filter(row -> order.equals(row.at("/order/id").asText())).findFirst().orElseThrow();
            assertEquals(accepted.path("orderNumber"), priorityTicket.at("/order/orderNumber"));
            assertTrue(priorityTicket.path("chefProgress").isArray());
            assertEquals(3L, db.sql("SELECT count(*) FROM order_priority_audit WHERE order_id = CAST(:id AS uuid)")
                    .param("id", order).query(Long.class).single());
        }
    }

    @Test
    void managerConfiguresRealStationsAvailabilityAndImmutableOrderRouting() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        UUID menu = dish();
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String stationPassword = token();
            var chef = staffWrite(manager, csrf, "POST", "", object().put("username", "station-chef")
                    .put("role", "CHEF").put("password", stationPassword), 201).at("/account/id").asText();
            var stations = json(manager.send(request("/admin/stations", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(3, stations.size());
            String station = stations.get(0).path("id").asText();
            var config = object().put("active", true).put("parallelSlots", 2)
                    .put("expectedVersion", stations.get(0).path("version").asLong());
            config.putArray("chefIds").add(chef);
            var assigned = configWrite(manager, csrf, "/stations/" + station, config, 200);
            assertEquals(0, assigned.path("qualifiedAvailableChefs").asInt());
            configWrite(manager, csrf, "/stations/" + station, config, 409);
            var availability = object().put("minutes", 60).put("expectedVersion", 1);
            configWrite(manager, csrf, "/chef-availability/" + chef, availability, 403);
            assertFalse(duty(kitchenSignIn(STAFF_TOKEN, "station-chef", stationPassword), 8, 1).path("availableUntil").isNull());
            var live = json(manager.send(request("/admin/stations", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(1, live.get(0).path("qualifiedAvailableChefs").asInt());
            var catalog = json(manager.send(request("/admin/catalog", null).GET().build(), HttpResponse.BodyHandlers.ofString()), 200);
            var edit = (ObjectNode) catalog.path("items").valueStream().filter(row -> menu.toString().equals(row.path("id").asText()))
                    .findFirst().orElseThrow().deepCopy();
            assertTrue(edit.path("preparation").isNull());
            var profile = object().put("stationId", station).put("durationSeconds", 420).put("upperDurationSeconds", 480);
            profile.putArray("options");
            edit.set("preparation", profile);
            edit.put("expectedVersion", edit.path("version").asLong());
            String route = "/menu-items/" + menu;
            var saved = configWrite(manager, csrf, route, edit, 200);
            assertEquals(1, saved.at("/preparation/version").asLong());
            String order = submitNew(terminal, session, menu);
            String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
            assertEquals("BEVERAGES", ticket(order).path("stationCodes").path(item).asText());
            assertFalse(get(terminal, "/orders/" + order, 200).has("stationCodes"));
            profile.put("stationId", stations.get(1).path("id").asText()).put("durationSeconds", 600).put("upperDurationSeconds", 660);
            configWrite(manager, csrf, route, edit, 409);
            edit.put("expectedVersion", saved.path("version").asLong());
            assertEquals(2, configWrite(manager, csrf, route, edit, 200).at("/preparation/version").asLong());
            assertEquals("BEVERAGES", ticket(order).path("stationCodes").path(item).asText());
            String later = submitNew(terminal, session, menu);
            String laterItem = get(terminal, "/orders/" + later, 200).at("/lines/0/id").asText();
            assertNotEquals("BEVERAGES", ticket(later).path("stationCodes").path(laterItem).asText());
            patch(item, "PREPARING", 1, 200);
            assertTrue(db.sql("""
                    SELECT planned_duration_seconds = 420 AND preparation_started_at IS NOT NULL
                    FROM accepted_order_item WHERE id = CAST(:id AS uuid)
                    """).param("id", item).query(Boolean.class).single());
        }
    }

    @Test
    void dishAndPreparationSaveAtomicallyAndValidateOptionWorkloads() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            UUID station = db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
            UUID category = db.sql("SELECT category_id FROM catalog_item WHERE id=:id")
                    .param("id", dish()).query(UUID.class).single();
            var dish = object().put("name", "Transactional profile tea").put("description", "Measured preparation")
                    .put("categoryId", category.toString()).put("cuisine", "INTERNATIONAL").put("displayOrder", 1)
                    .put("price", 220).put("servingSize", "250 ml").put("availability", "AVAILABLE");
            dish.putArray("ingredients").add("Tea");
            dish.putArray("allergens");
            dish.putArray("dietaryTags");
            var group = dish.putArray("customizationGroups").addObject().put("id", "finish").put("name", "Finish")
                    .put("selection", "EXTRA").put("minimum", 0).put("maximum", 1);
            group.putArray("choices").addObject().put("id", "honey").put("name", "Honey").put("priceAdjustment", 20);
            var profile = dish.putObject("preparation").put("stationId", UUID.randomUUID().toString())
                    .put("durationSeconds", 180).put("upperDurationSeconds", 120);
            var workload = profile.putArray("options").addObject().put("groupId", "finish").put("optionId", "honey")
                    .put("lowerSeconds", 15).put("upperSeconds", 25);
            for (int invalid = 0; invalid < 3; invalid++) {
                assertEquals(400, manager.send(managerPost("/admin/menu-items", csrf, dish), HttpResponse.BodyHandlers.discarding()).statusCode());
                if (invalid == 0) profile.put("upperDurationSeconds", 240);
                if (invalid == 1) {
                    profile.put("stationId", station.toString());
                    workload.put("optionId", "unknown");
                }
            }
            assertEquals(0L, db.sql("SELECT count(*) FROM catalog_item WHERE name='Transactional profile tea'").query(Long.class).single());
            workload.put("optionId", "honey");
            var saved = json(manager.send(managerPost("/admin/menu-items", csrf, dish), HttpResponse.BodyHandlers.ofString()), 201);
            assertEquals(1L, saved.at("/preparation/version").asLong());
            assertEquals(15, saved.at("/preparation/options/0/lowerSeconds").asInt());
            String id = saved.path("id").asText();
            dish.put("expectedVersion", saved.path("version").asLong()).put("price", 999);
            workload.put("upperSeconds", 10);
            configWrite(manager, csrf, "/menu-items/" + id, dish, 400);
            assertEquals(220, db.sql("SELECT price FROM catalog_item WHERE id=CAST(:id AS uuid)")
                    .param("id", id).query(java.math.BigDecimal.class).single().intValueExact());
            assertEquals(25, db.sql("SELECT upper_seconds FROM kitchen_option_workload WHERE menu_item_id=CAST(:id AS uuid)")
                    .param("id", id).query(Integer.class).single());
            var route = "/menu-items/" + id + "/trading";
            assertTrue(configWrite(manager, csrf, route, object().put("archived", true), 200).path("archived").asBoolean());
            assertFalse(configWrite(manager, csrf, route, object().put("archived", false), 200).path("archived").asBoolean());
        }
    }

    private static JsonNode configWrite(HttpClient manager, String csrf, String path, JsonNode body,
                                        int expected) throws Exception {
        var call = request("/admin" + path, null).header("X-CSRF-TOKEN", csrf).header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return json(manager.send(call, HttpResponse.BodyHandlers.ofString()), expected);
    }

    @Test
    void managerProvisionsAndDisablesWaiterWithNarrowPersonalHandoffPermission() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String password = token();
            String waiter = kitchenAccount(manager, csrf, "service-waiter", "WAITER", password);
            String workstation = issueWorkstation(manager, csrf, "Service pass").path("bearerToken").asText();
            String personal = kitchenSignIn(workstation, "service-waiter", password);
            String customer = terminal(true);
            String session = session(customer, "DINE_IN", 201);
            String order = submitNew(customer, session, dish());
            UUID unassignedTable = UUID.randomUUID();
            db.sql("INSERT INTO ordering_table(id,restaurant_id,display_number) VALUES (:id,:restaurant,'91')")
                    .param("id", unassignedTable).param("restaurant", RESTAURANT).update();
            String unrelated = terminal(false);
            db.sql("""
                    UPDATE ordering_terminal SET table_id=:table WHERE id=(
                        SELECT terminal_id FROM ordering_credential WHERE token_sha256=:hash)
                    """).param("table", unassignedTable).param("hash", digest(unrelated)).update();
            String outsideOrder = submitNew(unrelated, session(unrelated, "DINE_IN", 201), dish());
            String path = "/kitchen/orders/" + order + "/handoff";
            String item = ticket(order).at("/order/lines/0/id").asText();
            assertFalse(get(personal, "/kitchen/orders", 200).path("tickets").valueStream()
                    .anyMatch(entry -> order.equals(entry.at("/order/id").asText())));
            problem(send(personal, "POST", path, transition("SERVED", 1), null), 409, "WAITER_NOT_AVAILABLE");
            var assigned = object().put("expectedVersion", 1).put("takeawayAllowed", false);
            assigned.putArray("tableIds").add(TABLE.toString());
            configWrite(manager, csrf, "/service-duty/" + waiter, assigned, 200);
            duty(personal, 8, 2);
            var assignedTickets = get(personal, "/kitchen/orders", 200).path("tickets");
            assertFalse(assignedTickets.valueStream().anyMatch(entry -> outsideOrder.equals(entry.at("/order/id").asText())));
            assertEquals("RECEIVED", assignedTickets.valueStream()
                    .filter(entry -> order.equals(entry.at("/order/id").asText())).findFirst().orElseThrow()
                    .at("/order/status").asText());
            problem(send(personal, "POST", path, transition("SERVED", 1), null), 409, "INVALID_TRANSITION");
            problem(send(personal, "PATCH", itemPath(item), transition("PREPARING", 1), null), 403, "FORBIDDEN");
            problem(send(personal, "POST", "/kitchen/items/" + item + "/ownership", object(), null), 403, "FORBIDDEN");
            problem(send(personal, "POST", "/kitchen/items/" + item + "/allergy-review", object(), null), 403, "FORBIDDEN");
            problem(send(personal, "POST", "/kitchen/orders/" + order + "/rush", object(), null), 403, "FORBIDDEN");
            patch(item, "PREPARING", 1, 200);
            patch(item, "READY", 2, 200);
            assertEquals("READY", get(customer, "/orders/" + order, 200).path("status").asText());
            assertFalse(get(customer, "/sessions/" + session + "/review", 200).path("eligible").asBoolean());
            var shared = get(workstation, "/kitchen/orders", 200).path("tickets").valueStream()
                    .filter(entry -> order.equals(entry.at("/order/id").asText())).findFirst().orElseThrow();
            assertFalse(shared.has("itemChefs"));
            assertFalse(shared.path("order").has("totals"));
            assertFalse(shared.at("/order/lines/0/pricing").has("baseUnitMinor"));
            assertEquals("", shared.at("/order/lines/0/preparationInstructions").asText());
            problem(send(workstation, "POST", path, transition("SERVED", 3), null), 403, "FORBIDDEN");
            problem(send(PREP_TOKEN, "POST", path, transition("SERVED", 3), null), 403, "FORBIDDEN");
            problem(send(STAFF_TOKEN, "POST", path, transition("SERVED", 3), null), 403, "FORBIDDEN");
            problem(send(personal, "POST", path, transition("SERVED", 2), null), 409, "VERSION_CONFLICT");
            db.sql("UPDATE accepted_order_item SET allergy_review_status='PENDING_ALLERGY_REVIEW' WHERE id=CAST(:id AS uuid)")
                    .param("id", item).update();
            problem(send(personal, "POST", path, transition("SERVED", 3), null), 409, "REVIEW_REQUIRED");
            db.sql("UPDATE accepted_order_item SET allergy_review_status='NOT_REQUIRED' WHERE id=CAST(:id AS uuid)")
                    .param("id", item).update();
            var left = client.sendAsync(http(personal, "POST", path, transition("SERVED", 3), null),
                    HttpResponse.BodyHandlers.ofString());
            var right = client.sendAsync(http(personal, "POST", path, transition("SERVED", 3), null),
                    HttpResponse.BodyHandlers.ofString());
            var first = left.get(10, TimeUnit.SECONDS);
            var second = right.get(10, TimeUnit.SECONDS);
            boolean firstWon = first.statusCode() == 200;
            var result = json(firstWon ? first : second, 200);
            problem(firstWon ? second : first, 409, "VERSION_CONFLICT");
            assertEquals(waiter, result.at("/handoff/actorStaffId").asText());
            assertEquals("service-waiter", result.at("/handoff/actor").asText());
            assertEquals("WAITER", result.at("/handoff/actorRole").asText());
            assertEquals("READY", result.at("/handoff/previousStatus").asText());
            assertEquals("SERVED", result.at("/handoff/status").asText());
            assertEquals(3, result.at("/handoff/previousVersion").asInt());
            assertEquals(4, result.at("/handoff/version").asInt());
            assertFalse(result.has("itemChefs"));
            assertFalse(result.path("order").has("totals"));
            assertEquals(0, result.at("/order/lines/0/quantityProgress/ready").asInt());
            assertEquals(1, result.at("/order/lines/0/quantityProgress/handedOff").asInt());
            var live = get(personal, "/kitchen/orders", 200);
            assertFalse(live.path("tickets").valueStream().anyMatch(entry -> order.equals(entry.at("/order/id").asText())));
            assertEquals("SERVED", live.path("recentHandoffs").valueStream()
                    .filter(entry -> order.equals(entry.at("/order/id").asText())).findFirst().orElseThrow()
                    .at("/order/status").asText());
            assertFalse(get(workstation, "/kitchen/orders", 200).has("recentHandoffs"));
            assertTrue(get(customer, "/sessions/" + session + "/review", 200).path("eligible").asBoolean());
            assertFalse(get(customer, "/orders/" + order, 200).has("handoff"));
            assertTrue(get(personal, "/kitchen/history", 200).path("tickets").toString().contains("service-waiter"));
            problem(send(personal, "POST", path, transition("SERVED", 4), null), 409, "INVALID_TRANSITION");
            staffWrite(manager, csrf, "PATCH", "/" + waiter, object().put("expectedVersion", 3).put("state", "ARCHIVED"), 200);
            problem(send(personal, "POST", path, transition("SERVED", 4), null), 401, "UNAUTHENTICATED");
            assertEquals(waiter, db.sql("SELECT actor_staff_id FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", order).query(UUID.class).single().toString());
        }
    }

    @Test
    void explicitHandoffEnforcesScopeServiceModeReadinessAndOrderVersion() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        String order = submitNew(terminal, session, dish());
        String path = "/kitchen/orders/" + order + "/handoff";
        problem(send(terminal, "POST", path, transition("SERVED", 1), null), 403, "FORBIDDEN");
        problem(send(HANDOFF_TOKEN, "POST", path, transition("SERVED", 1), null), 409, "INVALID_TRANSITION");
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        problem(send(HANDOFF_TOKEN, "POST", path, transition("COLLECTED", 3), null), 409, "INVALID_TRANSITION");
        problem(send(HANDOFF_TOKEN, "POST", path, transition("SERVED", 2), null), 409, "VERSION_CONFLICT");
        JsonNode response = json(send(HANDOFF_TOKEN, "POST", path, transition("SERVED", 3), null), 200);
        assertEquals("SERVED", response.at("/order/lines/0/preparationStatus").asText());
        assertEquals("SERVED", get(terminal, "/orders/" + order, 200).path("status").asText());
        assertEquals(21025L, get(terminal, "/sessions/" + session + "/bill", 200).at("/totals/totalMinor").asLong());
        assertFalse(get(STAFF_TOKEN, "/kitchen/orders", 200).toString().contains(order));
        problem(send(terminal, "GET", "/kitchen/history", null, null), 403, "FORBIDDEN");
        var historyClient = LoopbackKitchenClient.create(server.getWebServer().getPort(), STAFF_TOKEN, tls.trust());
        try {
            var served = historyClient.loadHistory().get(5, java.util.concurrent.TimeUnit.SECONDS).stream()
                    .filter(ticket -> ticket.reference().equals(order)).findFirst().orElseThrow();
            assertEquals("SERVED", served.completion().status().name());
            assertNotNull(served.completion().at());
        } finally {
            historyClient.stop();
        }
        problem(send(HANDOFF_TOKEN, "POST", path, transition("SERVED", 3), null), 409, "VERSION_CONFLICT");
        assertEquals(1L, db.sql("SELECT count(*) FROM order_handoff WHERE order_id = CAST(:id AS uuid)")
                .param("id", order).query(Long.class).single());

        String pickupTerminal = terminal(false);
        String pickupSession = session(pickupTerminal, "TAKEAWAY", 201);
        String pickup = submitNew(pickupTerminal, pickupSession, dish());
        String pickupItem = get(pickupTerminal, "/orders/" + pickup, 200).at("/lines/0/id").asText();
        patch(pickupItem, "PREPARING", 1, 200);
        patch(pickupItem, "READY", 2, 200);
        assertEquals("COLLECTED", json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + pickup + "/handoff",
                transition("COLLECTED", 3), null), 200).at("/order/status").asText());
    }

    @Test
    void assistancePersistsAllTypesWithScopedHistoryAndIdempotentAcceptance() throws Exception {
        String terminal = terminal(true);
        String another = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        var types = java.util.List.of("WAITER", "DRINKING_WATER", "CUTLERY", "NAPKINS", "ORDER_HELP", "BILL", "OTHER");
        var key = UUID.randomUUID();
        ObjectNode other = object().put("sessionId", session).put("type", "OTHER").put("note", "Please help");
        for (String type : types.subList(0, 6)) {
            json(send(terminal, "POST", "/assistance", object().put("sessionId", session).put("type", type),
                    UUID.randomUUID()), 201);
        }
        JsonNode accepted = json(send(terminal, "POST", "/assistance", other, key), 201);
        String id = accepted.path("id").asText();
        assertEquals("SUBMITTED", accepted.path("status").asText());
        assertEquals("Table 07", accepted.path("serviceDestination").asText());
        assertEquals(accepted, json(send(terminal, "POST", "/assistance", other, key), 200));
        problem(send(terminal, "POST", "/assistance", other.deepCopy().put("note", "Changed"), key),
                409, "IDEMPOTENCY_CONFLICT");
        problem(send(terminal, "POST", "/assistance", other.deepCopy().put("type", "BILL"), UUID.randomUUID()),
                422, "INVALID_SELECTION");
        problem(send(another, "GET", "/sessions/" + session + "/assistance", null, null), 404, "NOT_FOUND");
        problem(send(another, "POST", "/assistance", other, UUID.randomUUID()), 404, "NOT_FOUND");
        problem(send(terminal, "GET", "/kitchen/assistance", null, null), 403, "FORBIDDEN");
        problem(send(terminal, "PATCH", "/kitchen/assistance/" + id, transition("ACKNOWLEDGED", 1), null),
                403, "FORBIDDEN");
        problem(send(STAFF_TOKEN, "PATCH", "/kitchen/assistance/" + id, transition("COMPLETED", 1), null),
                403, "FORBIDDEN");
        var first = get(terminal, "/sessions/" + session + "/assistance?limit=2", 200);
        assertEquals(2, first.path("requests").size());
        assertEquals(5, get(terminal, "/sessions/" + session + "/assistance?cursor="
                + first.path("nextCursor").asText(), 200).path("requests").size());
        assertEquals(7L, db.sql("""
                SELECT count(*) FROM assistance_request WHERE session_id = CAST(:id AS uuid)
                """).param("id", session).query(Long.class).single());
        var ack = json(send(HANDOFF_TOKEN, "PATCH", "/kitchen/assistance/" + id, transition("ACKNOWLEDGED", 1), null), 200);
        assertEquals("ACKNOWLEDGED", ack.path("status").asText());
        problem(send(HANDOFF_TOKEN, "PATCH", "/kitchen/assistance/" + id, transition("IN_PROGRESS", 1), null),
                409, "VERSION_CONFLICT");
        var replay = json(send(terminal, "POST", "/assistance", other, key), 200);
        assertEquals(id, replay.path("id").asText());
        assertEquals("ACKNOWLEDGED", replay.path("status").asText());
        assertEquals(ack.path("version"), replay.path("version"));
        assertEquals("ACKNOWLEDGED", assistanceState(terminal, session, id));
        assertTrue(get(terminal, "/sessions/" + session + "/bill", 200).path("orders").isEmpty());
    }

    @Test
    void mixedStationHandoffServesReadyLinesWithoutAdvancingOtherStations() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String workstation = issueWorkstation(manager, csrf, "Mixed station fixture").path("bearerToken").asText();
            String customer = terminal(true);
            String visit = session(customer, "DINE_IN", 201);
            String password = token();
            var chefs = new java.util.ArrayList<String>();
            var input = object().put("sessionId", visit);
            input.set("visitAllergy", none());
            var lines = input.putArray("lines");
            for (String code : java.util.List.of("HOT", "COLD", "BEVERAGES")) {
                UUID menu = dish();
                String username = "mixed-" + code.toLowerCase(java.util.Locale.ROOT);
                String chef = kitchenAccount(manager, csrf, username, "CHEF", password);
                UUID station = db.sql("SELECT id FROM kitchen_station WHERE code=:code")
                        .param("code", code).query(UUID.class).single();
                db.sql("INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds) VALUES (:menu,:station,60)")
                        .param("menu", menu).param("station", station).update();
                db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES (:station,CAST(:chef AS uuid))")
                        .param("station", station).param("chef", chef).update();
                String personal = kitchenSignIn(workstation, username, password);
                duty(personal, 4, 1);
                chefs.add(personal);
                var line = (ObjectNode) draft(visit, menu).at("/lines/0");
                if ("BEVERAGES".equals(code)) line.put("quantity", 14);
                lines.add(line);
            }
            var quote = json(send(customer, "POST", "/order-quotes", input, null), 200);
            var accepted = json(send(customer, "POST", "/orders", submitBody(input, quote), UUID.randomUUID()), 201);
            String orderId = accepted.path("id").asText();
            var ids = accepted.path("lines").valueStream().map(line -> line.path("id").asText()).toList();
            assertEquals(14, accepted.at("/lines/2/pricing/quantity").asInt());
            var kitchen = ticket(orderId);
            for (int i = 0; i < ids.size(); i++) {
                assertEquals(java.util.List.of("HOT", "COLD", "BEVERAGES").get(i),
                        kitchen.path("stationCodes").path(ids.get(i)).asText());
            }
            var claim = object().put("action", "CLAIMED").put("expectedVersion", 1);
            problem(send(chefs.getFirst(), "POST", "/kitchen/items/" + ids.get(1) + "/ownership", claim, null),
                    409, "CHEF_NOT_AVAILABLE");
            var concurrent = new java.util.ArrayList<CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < ids.size(); i++) {
                concurrent.add(client.sendAsync(http(chefs.get(i), "POST", "/kitchen/items/" + ids.get(i)
                        + "/ownership", claim, null), HttpResponse.BodyHandlers.ofString()));
            }
            for (var response : concurrent) json(response.get(10, TimeUnit.SECONDS), 200);
            for (int i = 0; i < ids.size(); i++) {
                json(send(chefs.get(i), "PATCH", itemPath(ids.get(i)), transition("PREPARING", 2), null), 200);
            }
            json(send(chefs.get(2), "PATCH", itemPath(ids.get(2)), transition("READY", 3), null), 200);
            var partial = get(customer, "/orders/" + orderId, 200);
            assertEquals("PREPARING", partial.path("status").asText());
            assertEquals("READY", partial.at("/lines/2/preparationStatus").asText());
            var servedBeverages = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + orderId + "/handoff",
                    transition("SERVED", partial.path("version").asInt()), null), 200);
            assertEquals("PREPARING", servedBeverages.at("/order/status").asText());
            assertEquals("PREPARING", servedBeverages.at("/order/lines/0/preparationStatus").asText());
            assertEquals("PREPARING", servedBeverages.at("/order/lines/1/preparationStatus").asText());
            assertEquals("SERVED", servedBeverages.at("/order/lines/2/preparationStatus").asText());
            assertEquals(14, db.sql("""
                    SELECT quantity FROM item_preparation_history
                    WHERE item_id=CAST(:item AS uuid) AND action='HANDOFF'
                    """).param("item", ids.get(2)).query(Integer.class).single());
            assertEquals(0, db.sql("SELECT count(*) FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", orderId).query(Integer.class).single());
            for (int i = 0; i < 2; i++) {
                json(send(chefs.get(i), "PATCH", itemPath(ids.get(i)), transition("READY", 3), null), 200);
            }
            var ready = get(customer, "/orders/" + orderId, 200);
            assertEquals("READY", ready.path("status").asText());
            json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + orderId + "/handoff",
                    transition("SERVED", ready.path("version").asInt()), null), 200);
        } finally {
            db.sql("UPDATE staff_account SET available_until=NULL WHERE username IN ('mixed-hot','mixed-cold','mixed-beverages')")
                    .update();
        }
    }

    @Test
    void personalChefsCanAllocateSixFiveAndThreeWithoutOverclaimingOrPrematureReadiness() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String workstation = issueWorkstation(manager, csrf, "Quantity preparation test").path("bearerToken").asText();
            String password = token();
            UUID menu = dish();
            UUID station = db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
            db.sql("INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds) VALUES (:menu,:station,60)")
                    .param("menu", menu).param("station", station).update();
            var chefs = new java.util.ArrayList<String>();
            for (int index = 0; index < 4; index++) {
                String username = "quantity-chef-" + index;
                kitchenAccount(manager, csrf, username, "CHEF", password);
                db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) SELECT :station,id FROM staff_account WHERE username=:name")
                        .param("station", station).param("name", username).update();
                String chef = kitchenSignIn(workstation, username, password);
                duty(chef, 8, 1);
                chefs.add(chef);
            }
            var terminal = terminal(true);
            var session = session(terminal, "DINE_IN", 201);
            var draft = draft(session, menu);
            ((ObjectNode) draft.at("/lines/0")).put("quantity", 14);
            var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
            var order = json(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
            String orderId = order.path("id").asText();
            String item = order.at("/lines/0/id").asText();
            String route = "/kitchen/items/" + item + "/allocations";
            var firstClaim = object().put("quantity", 6).put("expectedVersion", 1);
            problem(send(workstation, "POST", route, firstClaim, null), 403, "FORBIDDEN");
            db.sql("UPDATE staff_account SET available_until=now()-interval '1 second' WHERE username='quantity-chef-0'").update();
            problem(send(chefs.get(0), "POST", route, firstClaim, null), 409, "CHEF_NOT_AVAILABLE");
            db.sql("UPDATE staff_account SET available_until=now()+interval '1 hour' WHERE username='quantity-chef-0'").update();
            db.sql("DELETE FROM kitchen_station_chef WHERE station_id=:station AND chef_id="
                    + "(SELECT id FROM staff_account WHERE username='quantity-chef-0')").param("station", station).update();
            problem(send(chefs.get(0), "POST", route, firstClaim, null), 409, "CHEF_NOT_AVAILABLE");
            db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) SELECT :station,id FROM staff_account "
                    + "WHERE username='quantity-chef-0'").param("station", station).update();
            json(send(chefs.get(0), "POST", route, firstClaim, null), 200);
            problem(send(chefs.get(0), "POST", route, firstClaim, null), 409, "VERSION_CONFLICT");
            json(send(chefs.get(1), "POST", route, object().put("quantity", 5).put("expectedVersion", 2), null), 200);

            var finalClaim = object().put("quantity", 3).put("expectedVersion", 3);
            var left = client.sendAsync(http(chefs.get(2), "POST", route, finalClaim, null), HttpResponse.BodyHandlers.ofString());
            var right = client.sendAsync(http(chefs.get(3), "POST", route, finalClaim, null), HttpResponse.BodyHandlers.ofString());
            var leftResult = left.get(10, TimeUnit.SECONDS);
            var rightResult = right.get(10, TimeUnit.SECONDS);
            boolean leftWon = leftResult.statusCode() == 200;
            assertEquals(200, (leftWon ? leftResult : rightResult).statusCode());
            problem(leftWon ? rightResult : leftResult, 409, "VERSION_CONFLICT");
            String losingChef = chefs.get(leftWon ? 3 : 2);
            problem(send(losingChef, "POST", route, object().put("quantity", 1).put("expectedVersion", 4), null),
                    409, "QUANTITY_UNAVAILABLE");

            var released = get(chefs.get(0), route, 200).path("allocations").get(0);
            String releaseRoute = route + "/" + released.path("id").asText();
            var release = object().put("action", "RELEASED").put("expectedVersion", 1);
            json(send(chefs.get(0), "PATCH", releaseRoute, release, null), 200);
            problem(send(chefs.get(0), "PATCH", releaseRoute, release, null), 409, "VERSION_CONFLICT");
            assertEquals(6, get(terminal, "/orders/" + orderId, 200).at("/lines/0/quantityProgress/available").asInt());
            json(send(chefs.get(0), "POST", route, object().put("quantity", 6).put("expectedVersion", 5), null), 200);

            kitchenAccount(manager, csrf, "quantity-supervisor", "SUPERVISOR", password);
            String supervisor = kitchenSignIn(workstation, "quantity-supervisor", password);
            int ready = 0;
            for (String chef : java.util.List.of(chefs.get(0), chefs.get(1), chefs.get(leftWon ? 2 : 3))) {
                var allocation = get(chef, route, 200).path("allocations").valueStream()
                        .filter(row -> row.path("status").asText().equals("CLAIMED")).findFirst().orElseThrow();
                String action = route + "/" + allocation.path("id").asText();
                json(send(chef, "PATCH", action, object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
                if (chef.equals(chefs.get(1))) {
                    String targetId = db.sql("SELECT id FROM staff_account WHERE username=:name")
                            .param("name", leftWon ? "quantity-chef-3" : "quantity-chef-2").query(UUID.class).single().toString();
                    var transfer = object().put("action", "REASSIGNED").put("expectedVersion", 2)
                            .put("chefId", targetId).put("reason", "Cover unfinished units");
                    json(send(supervisor, "PATCH", action, transfer, null), 200);
                    problem(send(chef, "PATCH", action, object().put("action", "READY").put("expectedVersion", 3), null),
                            403, "FORBIDDEN");
                    json(send(losingChef, "PATCH", action, object().put("action", "READY").put("expectedVersion", 3), null), 200);
                } else {
                    json(send(chef, "PATCH", action, object().put("action", "READY").put("expectedVersion", 2), null), 200);
                }
                ready += allocation.path("quantity").asInt();
                var current = get(terminal, "/orders/" + orderId, 200);
                assertEquals(allocation.path("quantity").asInt(),
                        current.at("/lines/0/quantityProgress/ready").asInt());
                assertEquals(14-ready, current.at("/lines/0/quantityProgress/outstanding").asInt());
                assertEquals(ready == 14 ? "READY" : "PREPARING", current.path("status").asText());
                var waiterView = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("tickets").valueStream()
                        .filter(entry -> orderId.equals(entry.at("/order/id").asText())).findFirst().orElseThrow();
                assertEquals(allocation.path("quantity").asInt(),
                        waiterView.at("/order/lines/0/quantityProgress/ready").asInt());
                assertEquals(14-ready, waiterView.at("/order/lines/0/quantityProgress/outstanding").asInt());
                assertFalse(waiterView.has("itemChefs"));
                var handedOff = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + orderId + "/handoff",
                        transition("SERVED", current.path("version").asInt()), null), 200);
                assertEquals(ready, handedOff.at("/order/lines/0/quantityProgress/handedOff").asInt());
                assertEquals(14 - ready, handedOff.at("/order/lines/0/quantityProgress/outstanding").asInt());
                assertEquals(ready == 14 ? "SERVED" : "PREPARING", handedOff.at("/order/status").asText());
            }
            var events = get(supervisor, "/kitchen/items/" + item + "/preparation-history", 200).path("events");
            assertTrue(events.valueStream().anyMatch(event -> event.path("reason").asText().equals("Cover unfinished units")
                    && event.path("quantity").asInt() == 5 && event.path("actor").asText().equals("quantity-supervisor")));

            var all = json(send(terminal, "POST", "/orders", submitBody(draft,
                    json(send(terminal, "POST", "/order-quotes", draft, null), 200)), UUID.randomUUID()), 201);
            String allRoute = "/kitchen/items/" + all.at("/lines/0/id").asText() + "/allocations";
            json(send(chefs.get(0), "POST", allRoute, object().put("quantity", 14).put("expectedVersion", 1), null), 200);
            assertEquals(14, get(chefs.get(0), allRoute, 200).at("/allocations/0/quantity").asInt());

            var mixedDraft = draft(session, menu);
            ((ObjectNode) mixedDraft.at("/lines/0")).put("quantity", 2);
            var heldLine = (ObjectNode) draft(session, menu).at("/lines/0");
            heldLine.withObject("/allergy").put("kind", "DISCLOSED").putArray("allergens").add("FISH");
            mixedDraft.withArray("lines").add(heldLine);
            var mixedQuote = json(send(terminal, "POST", "/order-quotes", mixedDraft, null), 200);
            var mixedOrder = json(send(terminal, "POST", "/orders", submitBody(mixedDraft, mixedQuote), UUID.randomUUID()), 201);
            String mixedId = mixedOrder.path("id").asText();
            var originalHeld = mixedOrder.at("/lines/1");
            String heldId = originalHeld.path("id").asText();
            String heldRoute = "/kitchen/items/" + heldId;
            String eligibleRoute = "/kitchen/items/" + mixedOrder.at("/lines/0/id").asText() + "/allocations";
            assertEquals(mixedOrder.at("/lines/0/pricing/name"), originalHeld.at("/pricing/name"));
            assertEquals("PENDING_ALLERGY_REVIEW", originalHeld.path("allergyReviewStatus").asText());
            assertEquals("RECEIVED", originalHeld.path("preparationStatus").asText());
            var waiterTicket = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("tickets").valueStream()
                    .filter(entry -> mixedId.equals(entry.at("/order/id").asText())).findFirst().orElseThrow();
            assertEquals("PENDING_ALLERGY_REVIEW", waiterTicket.at("/order/lines/1/allergyReviewStatus").asText());
            assertTrue(waiterTicket.at("/order/lines/1/allergyRisk/ingredientMatches").isEmpty());

            var one = object().put("quantity", 1).put("expectedVersion", 1);
            var eligibleClaim = client.sendAsync(http(chefs.get(0), "POST", eligibleRoute, one, null),
                    HttpResponse.BodyHandlers.ofString());
            var blockedClaim = client.sendAsync(http(chefs.get(1), "POST", heldRoute + "/allocations", one, null),
                    HttpResponse.BodyHandlers.ofString());
            json(eligibleClaim.get(10, TimeUnit.SECONDS), 200);
            problem(blockedClaim.get(10, TimeUnit.SECONDS), 409, "REVIEW_REQUIRED");
            assertEquals(originalHeld, get(terminal, "/orders/" + mixedId, 200).at("/lines/1"));
            json(send(chefs.get(1), "POST", eligibleRoute, one.deepCopy().put("expectedVersion", 2), null), 200);

            String firstUnit = eligibleRoute + "/" + get(chefs.get(0), eligibleRoute, 200).at("/allocations/0/id").asText();
            String secondUnit = eligibleRoute + "/" + get(chefs.get(1), eligibleRoute, 200).at("/allocations/0/id").asText();
            var start = object().put("action", "STARTED").put("expectedVersion", 1);
            var releaseUnit = object().put("action", "RELEASED").put("expectedVersion", 1);
            problem(send(chefs.get(1), "PATCH", firstUnit, start, null), 403, "FORBIDDEN");
            problem(send(chefs.get(0), "PATCH", heldRoute + "/allocations/" + firstUnit.substring(firstUnit.lastIndexOf('/') + 1),
                    start, null), 409, "REVIEW_REQUIRED");
            var starting = client.sendAsync(http(chefs.get(0), "PATCH", firstUnit, start, null), HttpResponse.BodyHandlers.ofString());
            var releasing = client.sendAsync(http(chefs.get(1), "PATCH", secondUnit, releaseUnit, null), HttpResponse.BodyHandlers.ofString());
            json(starting.get(10, TimeUnit.SECONDS), 200);
            json(releasing.get(10, TimeUnit.SECONDS), 200);
            var onStart = get(terminal, "/orders/" + mixedId, 200);
            assertEquals(1, onStart.at("/lines/0/quantityProgress/preparing").asInt());
            assertEquals(1, onStart.at("/lines/0/quantityProgress/available").asInt());
            assertEquals(originalHeld, onStart.at("/lines/1"));
            json(send(chefs.get(0), "PATCH", firstUnit, object().put("action", "READY").put("expectedVersion", 2), null), 200);
            var partial = get(terminal, "/orders/" + mixedId, 200);
            assertEquals(1, partial.at("/lines/0/quantityProgress/ready").asInt());
            assertEquals("PREPARING", partial.path("status").asText());
            assertEquals(originalHeld, partial.at("/lines/1"));
            assertEquals(0, db.sql("SELECT count(*) FROM order_item_allocation WHERE item_id=CAST(:id AS uuid)")
                    .param("id", heldId).query(Integer.class).single());
            var servedClearUnit = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + mixedId + "/handoff",
                    transition("SERVED", partial.path("version").asInt()), null), 200);
            assertEquals("PREPARING", servedClearUnit.at("/order/status").asText());
            assertEquals(1, servedClearUnit.at("/order/lines/0/quantityProgress/handedOff").asInt());
            assertEquals(1, servedClearUnit.at("/order/lines/0/quantityProgress/outstanding").asInt());
            assertEquals("RECEIVED", servedClearUnit.at("/order/lines/1/preparationStatus").asText());
            assertEquals("PENDING_ALLERGY_REVIEW",
                    servedClearUnit.at("/order/lines/1/allergyReviewStatus").asText());
            assertEquals(originalHeld, get(terminal, "/orders/" + mixedId, 200).at("/lines/1"));
            assertEquals(0, db.sql("SELECT count(*) FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", mixedId).query(Integer.class).single());
            json(send(chefs.get(0), "POST", heldRoute + "/allergy-review",
                    object().put("decision", "DECLINE").put("reason", "Fixture cannot clear risk").put("expectedVersion", 1), null), 200);
            problem(send(chefs.get(0), "POST", heldRoute + "/allocations", one.put("expectedVersion", 2), null),
                    409, "REVIEW_REQUIRED");
            var afterDecline = get(terminal, "/orders/" + mixedId, 200);
            String finalClaimRoute = "/kitchen/items/" + mixedOrder.at("/lines/0/id").asText() + "/allocations";
            json(send(chefs.get(0), "POST", finalClaimRoute,
                    object().put("quantity", 1).put("expectedVersion", afterDecline.at("/lines/0/version").asInt()), null), 200);
            var lastAllocationClaim = get(chefs.get(0), finalClaimRoute, 200).at("/allocations").valueStream()
                    .filter(allocation -> allocation.path("status").asText().equals("CLAIMED")).findFirst().orElseThrow();
            String finalAllocation = finalClaimRoute + "/" + lastAllocationClaim.path("id").asText();
            json(send(chefs.get(0), "PATCH", finalAllocation,
                    object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
            json(send(chefs.get(0), "PATCH", finalAllocation,
                    object().put("action", "READY").put("expectedVersion", 2), null), 200);
            var readyForFinalHandoff = get(terminal, "/orders/" + mixedId, 200);
            assertEquals("READY", readyForFinalHandoff.path("status").asText());
            assertEquals(1, readyForFinalHandoff.at("/lines/0/quantityProgress/ready").asInt());
            assertEquals(1, readyForFinalHandoff.at("/lines/0/quantityProgress/handedOff").asInt());
            var completed = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + mixedId + "/handoff",
                    transition("SERVED", readyForFinalHandoff.path("version").asInt()), null), 200);
            assertEquals("SERVED", completed.at("/order/status").asText());
            assertEquals(2, completed.at("/order/lines/0/quantityProgress/handedOff").asInt());
        } finally {
            db.sql("UPDATE staff_account SET available_until=NULL WHERE username LIKE 'quantity-chef-%'").update();
        }
    }

    @Test
    void allocatedReadyUnitsCanBeHandedOffIndependentlyAndRecoverAcrossRestart() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String workstation = issueWorkstation(manager, csrf, "Partial handoff fixture").path("bearerToken").asText();
            UUID menu = dish();
            UUID hotStation = db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
            UUID chefTwoId = db.sql("SELECT id FROM staff_account WHERE username='regression-allergy-chef'")
                    .query(UUID.class).single();
            db.sql("""
                    INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds)
                    VALUES (:menu,:station,60)
                    """).param("menu", menu).param("station", hotStation).update();
            db.sql("""
                    INSERT INTO kitchen_station_chef(station_id,chef_id)
                    VALUES (:station,:chef),(:station,:other)
                    ON CONFLICT DO NOTHING
                    """).param("station", hotStation).param("chef", PREP_CHEF).param("other", chefTwoId).update();
            String chefTwo = kitchenSignIn(workstation, "regression-allergy-chef", CHEF_PASSWORD);
            duty(PREP_TOKEN, 4, 1);
            duty(chefTwo, 4, 1);
            String secondWaiter = createWaiter("partial-concurrent-waiter");

            String customer = terminal(true);
            String visit = session(customer, "DINE_IN", 201);
            var input = draft(visit, menu);
            ((ObjectNode) input.at("/lines/0")).put("quantity", 5).put("packagedQuantity", 2);
            var quote = json(send(customer, "POST", "/order-quotes", input, null), 200);
            var accepted = json(send(customer, "POST", "/orders", submitBody(input, quote), UUID.randomUUID()), 201);
            String orderId = accepted.path("id").asText();
            String itemId = accepted.at("/lines/0/id").asText();
            String allocations = "/kitchen/items/" + itemId + "/allocations";
            json(send(PREP_TOKEN, "POST", allocations, object().put("quantity", 2).put("expectedVersion", 1), null), 200);
            json(send(chefTwo, "POST", allocations, object().put("quantity", 3).put("expectedVersion", 2), null), 200);
            String firstAllocation = allocations + "/" + get(PREP_TOKEN, allocations, 200).at("/allocations/0/id").asText();
            String secondAllocation = allocations + "/" + get(chefTwo, allocations, 200).at("/allocations/0/id").asText();
            json(send(PREP_TOKEN, "PATCH", firstAllocation,
                    object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
            json(send(chefTwo, "PATCH", secondAllocation,
                    object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
            json(send(PREP_TOKEN, "PATCH", firstAllocation,
                    object().put("action", "READY").put("expectedVersion", 2), null), 200);

            var beforeHandoff = get(customer, "/orders/" + orderId, 200);
            assertEquals("PREPARING", beforeHandoff.path("status").asText());
            assertEquals(2, beforeHandoff.at("/lines/0/quantityProgress/ready").asInt());
            assertEquals(3, beforeHandoff.at("/lines/0/quantityProgress/preparing").asInt());
            assertEquals(0, beforeHandoff.at("/lines/0/quantityProgress/handedOff").asInt());
            assertEquals(3, beforeHandoff.at("/lines/0/quantityProgress/outstanding").asInt());

            var waiterTicket = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("tickets").valueStream()
                    .filter(entry -> orderId.equals(entry.at("/order/id").asText())).findFirst().orElseThrow();
            assertEquals(2, waiterTicket.at("/order/lines/0/quantityProgress/ready").asInt());
            assertEquals(3, waiterTicket.at("/order/lines/0/quantityProgress/outstanding").asInt());
            var managerPage = json(manager.send(request("/admin/kitchen/priority", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            var managerTicket = managerPage.path("tickets").valueStream()
                    .filter(entry -> orderId.equals(entry.at("/order/id").asText())).findFirst().orElseThrow();
            assertEquals(3, managerTicket.at("/order/lines/0/quantityProgress/outstanding").asInt());

            var payable = get(customer, "/sessions/" + visit + "/payable-balance", 200);
            assertTrue(payable.path("blockedReasons").toString().contains("HANDOFF_REQUIRED"));
            assertFalse(payable.path("readyToFinish").asBoolean());

            long oldVersion = beforeHandoff.path("version").asLong();
            String handoffPath = "/kitchen/orders/" + orderId + "/handoff";
            sendDroppingResponse(HANDOFF_TOKEN, handoffPath, transition("SERVED", Math.toIntExact(oldVersion)));
            JsonNode afterDroppedResponse = null;
            for (int attempt = 0; attempt < 50; attempt++) {
                var current = get(customer, "/orders/" + orderId, 200);
                if (current.at("/lines/0/quantityProgress/handedOff").asInt() == 2) {
                    afterDroppedResponse = current;
                    break;
                }
                Thread.sleep(20);
            }
            assertNotNull(afterDroppedResponse, "The handoff must commit even when the response is discarded.");
            assertEquals("PREPARING", afterDroppedResponse.path("status").asText());
            assertEquals(3, afterDroppedResponse.at("/lines/0/quantityProgress/preparing").asInt());
            assertEquals(3, afterDroppedResponse.at("/lines/0/quantityProgress/outstanding").asInt());
            problem(send(secondWaiter, "POST", handoffPath, transition("SERVED", Math.toIntExact(oldVersion)), null),
                    409, "VERSION_CONFLICT");
            assertEquals(1, db.sql("""
                    SELECT count(*) FROM order_item_allocation_event e JOIN order_item_allocation a ON a.id=e.allocation_id
                    WHERE a.item_id=CAST(:item AS uuid) AND e.action='HANDOFF'
                    """).param("item", itemId).query(Integer.class).single());
            assertEquals(0, db.sql("SELECT count(*) FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", orderId).query(Integer.class).single());

            var partialAudit = json(manager.send(request("/admin/orders/" + orderId + "/audit", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertTrue(partialAudit.path("events").valueStream().anyMatch(event ->
                    event.path("category").asText().equals("Handoff")
                            && event.path("action").asText().equals("HANDOFF")
                            && event.path("quantity").asInt() == 2));

            restartServer();
            var recovered = get(customer, "/orders/" + orderId, 200);
            assertEquals("PREPARING", recovered.path("status").asText());
            assertEquals(2, recovered.at("/lines/0/quantityProgress/handedOff").asInt());
            assertEquals(3, recovered.at("/lines/0/quantityProgress/preparing").asInt());
            var recoveredWaiter = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("tickets").valueStream()
                    .filter(entry -> orderId.equals(entry.at("/order/id").asText())).findFirst().orElseThrow();
            assertEquals(3, recoveredWaiter.at("/order/lines/0/quantityProgress/outstanding").asInt());

            json(send(chefTwo, "PATCH", secondAllocation,
                    object().put("action", "READY").put("expectedVersion", 2), null), 200);
            var readyForFinalHandoff = get(customer, "/orders/" + orderId, 200);
            assertEquals("READY", readyForFinalHandoff.path("status").asText());
            assertEquals(3, readyForFinalHandoff.at("/lines/0/quantityProgress/ready").asInt());
            assertEquals(2, readyForFinalHandoff.at("/lines/0/quantityProgress/handedOff").asInt());
            assertEquals(0, readyForFinalHandoff.at("/lines/0/quantityProgress/outstanding").asInt());

            var firstWaiter = client.sendAsync(http(HANDOFF_TOKEN, "POST", handoffPath,
                    transition("SERVED", readyForFinalHandoff.path("version").asInt()), null), HttpResponse.BodyHandlers.ofString());
            var secondWaiterResponse = client.sendAsync(http(secondWaiter, "POST", handoffPath,
                    transition("SERVED", readyForFinalHandoff.path("version").asInt()), null), HttpResponse.BodyHandlers.ofString());
            var firstReply = firstWaiter.get(10, TimeUnit.SECONDS);
            var secondReply = secondWaiterResponse.get(10, TimeUnit.SECONDS);
            var successful = firstReply.statusCode() == 200 ? firstReply : secondReply;
            var stale = firstReply.statusCode() == 409 ? firstReply : secondReply;
            assertEquals(200, successful.statusCode());
            problem(stale, 409, "VERSION_CONFLICT");
            var completed = json(successful, 200);
            assertEquals("SERVED", completed.at("/order/status").asText());
            assertEquals(5, completed.at("/order/lines/0/quantityProgress/handedOff").asInt());
            assertEquals(1, db.sql("SELECT count(*) FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", orderId).query(Integer.class).single());
            assertEquals("SERVED", db.sql("SELECT status FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", orderId).query(String.class).single());
            assertEquals(2, db.sql("""
                    SELECT count(*) FROM order_item_allocation_event e JOIN order_item_allocation a ON a.id=e.allocation_id
                    WHERE a.item_id=CAST(:item AS uuid) AND e.action='HANDOFF'
                    """).param("item", itemId).query(Integer.class).single());

            try (var managerAfterRestart = HttpClient.newBuilder().sslContext(tls.trust())
                    .cookieHandler(new CookieManager()).build()) {
                managerLogin(managerAfterRestart);
                var finalAudit = json(managerAfterRestart.send(request("/admin/orders/" + orderId + "/audit", null).GET().build(),
                        HttpResponse.BodyHandlers.ofString()), 200);
                assertTrue(finalAudit.path("events").valueStream().anyMatch(event ->
                        event.path("category").asText().equals("Handoff")
                                && event.path("action").asText().equals("HANDOFF")
                                && event.path("quantity").asInt() == 3));
            }

            String takeawayCustomer = terminal(true);
            String takeawayVisit = session(takeawayCustomer, "TAKEAWAY", 201);
            var takeawayDraft = draft(takeawayVisit, menu);
            ((ObjectNode) takeawayDraft.at("/lines/0")).put("quantity", 5);
            var takeawayQuote = json(send(takeawayCustomer, "POST", "/order-quotes", takeawayDraft, null), 200);
            assertEquals(takeawayVisit, takeawayQuote.path("sessionId").asText());
            assertEquals(0, db.sql("SELECT count(*) FROM accepted_order WHERE session_id=CAST(:id AS uuid)")
                    .param("id", takeawayVisit).query(Integer.class).single());
            var takeawayOrder = json(send(takeawayCustomer, "POST", "/orders",
                    submitBody(takeawayDraft, takeawayQuote), UUID.randomUUID()), 201);
            String takeawayId = takeawayOrder.path("id").asText();
            String takeawayItem = takeawayOrder.at("/lines/0/id").asText();
            String takeawayAllocations = "/kitchen/items/" + takeawayItem + "/allocations";
            json(send(PREP_TOKEN, "POST", takeawayAllocations,
                    object().put("quantity", 2).put("expectedVersion", 1), null), 200);
            json(send(chefTwo, "POST", takeawayAllocations,
                    object().put("quantity", 3).put("expectedVersion", 2), null), 200);
            String takeawayFirst = takeawayAllocations + "/"
                    + get(PREP_TOKEN, takeawayAllocations, 200).at("/allocations/0/id").asText();
            String takeawaySecond = takeawayAllocations + "/"
                    + get(chefTwo, takeawayAllocations, 200).at("/allocations/0/id").asText();
            json(send(PREP_TOKEN, "PATCH", takeawayFirst,
                    object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
            json(send(chefTwo, "PATCH", takeawaySecond,
                    object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
            json(send(PREP_TOKEN, "PATCH", takeawayFirst,
                    object().put("action", "READY").put("expectedVersion", 2), null), 200);
            var takeawayPartial = get(takeawayCustomer, "/orders/" + takeawayId, 200);
            var collectedPartial = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + takeawayId + "/handoff",
                    transition("COLLECTED", takeawayPartial.path("version").asInt()), null), 200);
            assertEquals("PREPARING", collectedPartial.at("/order/status").asText());
            assertEquals(2, collectedPartial.at("/order/lines/0/quantityProgress/handedOff").asInt());
            assertEquals(3, collectedPartial.at("/order/lines/0/quantityProgress/outstanding").asInt());
            json(send(chefTwo, "PATCH", takeawaySecond,
                    object().put("action", "READY").put("expectedVersion", 2), null), 200);
            var takeawayReady = get(takeawayCustomer, "/orders/" + takeawayId, 200);
            var collected = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + takeawayId + "/handoff",
                    transition("COLLECTED", takeawayReady.path("version").asInt()), null), 200);
            assertEquals("COLLECTED", collected.at("/order/status").asText());
            assertEquals(5, collected.at("/order/lines/0/quantityProgress/handedOff").asInt());
            assertEquals("COLLECTED", db.sql("SELECT status FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                    .param("id", takeawayId).query(String.class).single());

            String prefix = "/sessions/" + takeawayVisit;
            String pickup = get(takeawayCustomer, prefix, 200).path("pickupReference").asText();
            long beforePayment = get(takeawayCustomer, prefix + "/payable-balance", 200).path("billVersion").asLong();
            problem(send(takeawayCustomer, "POST", prefix + "/close",
                    object().put("expectedBillVersion", beforePayment), null), 409, "OUTSTANDING_BALANCE");
            var payment = json(send(takeawayCustomer, "POST", prefix + "/payments",
                    object().put("method", "CASH").put("expectedBillVersion", beforePayment), UUID.randomUUID()), 201);
            String paymentId = payment.path("id").asText();
            managerLogin(manager);
            String settlementCsrf = manager.send(request("/admin/csrf", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            collectManagerCash(manager, settlementCsrf, paymentId);
            var settled = get(takeawayCustomer, prefix + "/payments/" + paymentId, 200);
            String receipt = settled.path("receiptId").asText();
            assertEquals("SUCCEEDED", settled.path("status").asText());
            assertEquals(pickup, get(takeawayCustomer, prefix + "/receipts/" + receipt, 200)
                    .at("/service/pickupReference").asText());
            var closed = json(send(takeawayCustomer, "POST", prefix + "/close",
                    object().put("expectedBillVersion", beforePayment + 1), null), 200);
            assertEquals("CLOSED", closed.path("status").asText());

            String next = session(takeawayCustomer, "TAKEAWAY", 201);
            assertNotEquals(takeawayVisit, next);
            assertNotEquals(pickup, get(takeawayCustomer, "/sessions/" + next, 200).path("pickupReference").asText());
            problem(send(takeawayCustomer, "GET", "/orders/" + takeawayId, null, null), 404, "NOT_FOUND");
            problem(send(takeawayCustomer, "GET", prefix + "/receipts/" + receipt, null, null), 404, "NOT_FOUND");
            assertEquals(1, db.sql("SELECT count(*) FROM payment_receipt WHERE payment_id=CAST(:id AS uuid)")
                    .param("id", paymentId).query(Integer.class).single());
        } finally {
            db.sql("UPDATE staff_account SET available_until=NULL WHERE username IN "
                    + "('regression-prep-chef','regression-allergy-chef','partial-concurrent-waiter')").update();
        }
    }

    @Test
    void signedInChefsOwnIndividualItemsAndSupervisorReassignsWithHistory() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String workstation = issueWorkstation(manager, csrf, "Preparation test").path("bearerToken").asText();
            String password = token();
            String alice = kitchenAccount(manager, csrf, "prep-alice", "CHEF", password);
            String bob = kitchenAccount(manager, csrf, "prep-bob", "CHEF", password);
            String supervisor = kitchenAccount(manager, csrf, "prep-supervisor", "SUPERVISOR", password);
            UUID menu = dish();
            UUID station = db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
            db.sql("""
                    INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds)
                    VALUES (:menu,:station,60)
                    """).param("menu", menu).param("station", station).update();
            db.sql("""
                    INSERT INTO kitchen_station_chef(station_id,chef_id)
                    SELECT :station,id FROM staff_account WHERE username IN ('prep-alice','prep-bob')
                    """).param("station", station).update();
            String aliceToken = kitchenSignIn(workstation, "prep-alice", password);
            assertFalse(get(aliceToken, "/kitchen/staff-duty", 200).path("onDuty").asBoolean());
            var startShift = http(aliceToken, "PATCH", "/kitchen/staff-duty", object().put("hours", 8).put("expectedVersion", 1), null);
            var left = client.sendAsync(startShift, HttpResponse.BodyHandlers.ofString());
            var right = client.sendAsync(startShift, HttpResponse.BodyHandlers.ofString());
            var started = left.get(10, TimeUnit.SECONDS);
            var duplicate = right.get(10, TimeUnit.SECONDS);
            if (duplicate.statusCode() == 200) {
                var swap = started;
                started = duplicate;
                duplicate = swap;
            }
            var shift = json(started, 200);
            assertEquals(409, duplicate.statusCode());
            assertEquals(Duration.ofHours(8), Duration.between(java.time.OffsetDateTime.parse(shift.path("shiftStartedAt").asText()),
                    java.time.OffsetDateTime.parse(shift.path("availableUntil").asText())));

            var terminal = terminal(true);
            var session = session(terminal, "DINE_IN", 201);
            var draft = draft(session, menu);
            draft.withArray("lines").add(draft(session, menu).at("/lines/0"));
            var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
            var order = json(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
            String first = order.at("/lines/0/id").asText();
            String second = order.at("/lines/1/id").asText();
            String one = "/kitchen/items/" + first + "/ownership";
            String two = "/kitchen/items/" + second + "/ownership";
            var claim = object().put("action", "CLAIMED").put("expectedVersion", 1);
            problem(send(workstation, "POST", one, claim, null), 403, "FORBIDDEN");
            problem(send(workstation, "POST", "/kitchen/staff-session",
                    object().put("username", "prep-alice").put("password", token()), null), 401, "UNAUTHENTICATED");
            String bobToken = kitchenSignIn(workstation, "prep-bob", password);
            String supervisorToken = kitchenSignIn(workstation, "prep-supervisor", password);
            problem(send(bobToken, "POST", two, claim, null), 409, "CHEF_NOT_AVAILABLE");
            duty(bobToken, 4, 1);
            var claims = java.util.List.of(client.sendAsync(http(aliceToken, "POST", one, claim, null),
                    HttpResponse.BodyHandlers.ofString()), client.sendAsync(http(bobToken, "POST", one, claim, null),
                    HttpResponse.BodyHandlers.ofString()));
            var firstReply = claims.getFirst().get();
            var secondReply = claims.getLast().get();
            boolean aliceWon = firstReply.statusCode() == 200;
            json(aliceWon ? firstReply : secondReply, 200);
            problem(aliceWon ? secondReply : firstReply, 409, "VERSION_CONFLICT");
            String owner = aliceWon ? aliceToken : bobToken;
            String other = aliceWon ? bobToken : aliceToken;
            String otherId = aliceWon ? bob : alice;
            String ownerId = aliceWon ? alice : bob;
            json(send(other, "POST", two, claim, null), 200);
            problem(send(other, "PATCH", itemPath(first), transition("PREPARING", 2), null), 403, "FORBIDDEN");
            json(send(owner, "PATCH", itemPath(first), transition("PREPARING", 2), null), 200);
            var ended = configWrite(manager, csrf, "/chef-availability/" + ownerId,
                    object().put("minutes", 0).put("expectedVersion", 2), 200);
            assertFalse(ended.path("availableUntil").isNull());
            assertEquals(1, ended.path("unfinishedItems").asInt());
            assertEquals(ownerId, ticket(order.path("id").asText()).path("itemChefs").path(first).path("id").asText());
            assertFalse(ticket(order.path("id").asText()).path("itemChefs").path(first).path("onDuty").asBoolean());
            problem(send(owner, "PATCH", itemPath(first), transition("READY", 3), null), 409, "CHEF_NOT_AVAILABLE");
            var reassign = object().put("action", "REASSIGNED").put("expectedVersion", 3)
                    .put("chefId", otherId).put("reason", "Shift coverage");
            problem(send(workstation, "POST", one, reassign, null), 403, "FORBIDDEN");
            json(send(supervisorToken, "POST", one, reassign, null), 200);
            problem(send(owner, "PATCH", itemPath(first), transition("READY", 4), null), 403, "FORBIDDEN");
            json(send(other, "PATCH", itemPath(first), transition("READY", 4), null), 200);
            var events = get(other, "/kitchen/items/" + first + "/preparation-history", 200).path("events");
            assertEquals(java.util.List.of("CLAIMED", "STARTED", "REASSIGNED", "READY"),
                    java.util.stream.StreamSupport.stream(events.spliterator(), false).map(event -> event.path("action").asText()).toList());
            assertEquals("Shift coverage", events.get(2).path("reason").asText());
            assertEquals("prep-supervisor", events.get(2).path("actor").asText());
            assertNotEquals(events.get(0).path("actor"), events.get(3).path("actor"));
            staffWrite(manager, csrf, "PATCH", "/" + ownerId, object().put("state", "DEACTIVATED").put("expectedVersion", 3), 200);
            configWrite(manager, csrf, "/chef-availability/" + ownerId, object().put("minutes", 480).put("expectedVersion", 4), 403);
            staffWrite(manager, csrf, "PATCH", "/" + ownerId, object().put("state", "ARCHIVED").put("expectedVersion", 4), 200);
            configWrite(manager, csrf, "/chef-availability/" + ownerId, object().put("minutes", 480).put("expectedVersion", 5), 403);
            var chefs = json(manager.send(request("/admin/chef-availability", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertTrue(chefs.valueStream().anyMatch(chef -> ownerId.equals(chef.path("id").asText())
                    && chef.path("archived").asBoolean() && !chef.path("eligible").asBoolean()));
            var held = draft(session, menu);
            held.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
            var heldQuote = json(send(terminal, "POST", "/order-quotes", held, null), 200);
            String heldItem = json(send(terminal, "POST", "/orders", submitBody(held, heldQuote), UUID.randomUUID()), 201)
                    .at("/lines/0/id").asText();
            problem(send(other, "POST", "/kitchen/items/" + heldItem + "/ownership", claim, null), 409, "REVIEW_REQUIRED");
            problem(send(other, "PATCH", itemPath(heldItem), transition("PREPARING", 1), null), 409, "REVIEW_REQUIRED");
            db.sql("UPDATE ordering_credential SET revoked_at=now() WHERE id=(SELECT credential_id FROM staff_account WHERE id=CAST(:id AS uuid))")
                    .param("id", otherId).update();
            problem(send(other, "PATCH", itemPath(second), transition("PREPARING", 2), null), 401, "UNAUTHENTICATED");
            assertEquals(204, send(supervisorToken, "DELETE", "/kitchen/staff-session", null, null).statusCode());
            problem(send(supervisorToken, "GET", "/kitchen/orders", null, null), 401, "UNAUTHENTICATED");
            db.sql("UPDATE staff_account SET available_until=NULL WHERE username IN ('prep-alice','prep-bob')").update();
        }
    }

    private static String kitchenAccount(HttpClient manager, String csrf, String username, String role, String password)
            throws Exception {
        var created = staffWrite(manager, csrf, "POST", "", object().put("username", username)
                .put("role", role).put("password", password), 201);
        assertFalse(created.has("bearerToken"));
        return created.at("/account/id").asText();
    }

    private static String kitchenSignIn(String workstation, String username, String password) throws Exception {
        return json(send(workstation, "POST", "/kitchen/staff-session",
                object().put("username", username).put("password", password), null), 201).path("sessionToken").asText();
    }

    @Test
    void workstationCredentialsAreRestrictedAndRevocable() throws Exception {
        String path = "/admin/kitchen-workstations";
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        String order = submitNew(terminal, session, dish());
        String item = ticket(order).at("/order/lines/0/id").asText();
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            assertEquals(403, manager.send(request(path, null).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"label\":\"Missing CSRF\"}")).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());
            var issued = issueWorkstation(manager, csrf, "Shared test display");
            String token = issued.path("bearerToken").asText();
            UUID id = UUID.fromString(issued.at("/workstation/id").asText());
            assertTrue(token.matches("ws_[A-Za-z0-9_-]{43}"));
            var listed = manager.send(request(path, null).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, listed.statusCode());
            assertFalse(listed.body().contains("bearerToken"));
            assertTrue(listed.body().contains(id.toString()));
            assertTrue(get(token, "/kitchen/orders", 200).path("tickets").toString().contains(order));
            get(token, "/kitchen/assistance", 200);
            problem(send("ws_" + token(), "GET", "/kitchen/orders", null, null), 401, "UNAUTHENTICATED");
            problem(send(token, "PATCH", itemPath(item), transition("PREPARING", 1), null), 403, "FORBIDDEN");
            problem(send(token, "POST", "/kitchen/items/" + item + "/allergy-review", object(), null), 403, "FORBIDDEN");
            for (String action : new String[]{"rush", "delayed", "handoff"}) {
                problem(send(token, "POST", "/kitchen/orders/" + order + "/" + action, object(), null), 403, "FORBIDDEN");
            }
            for (String restricted : new String[]{"/kitchen/history", "/kitchen/reviews", "/sessions/" + session}) {
                problem(send(token, "GET", restricted, null, null), 403, "FORBIDDEN");
            }
            assertEquals(401, send(token, "GET", path, null, null).statusCode());
            assertEquals(401, send(token, "GET", "/admin/staff", null, null).statusCode());
            assertEquals(403, send(token, "POST", "/admin/payments/" + UUID.randomUUID() + "/review-cash",
                    object(), null).statusCode());
            var revoke = request(path + "/" + id, null).header("X-CSRF-TOKEN", csrf).DELETE().build();
            assertEquals(204, manager.send(revoke, HttpResponse.BodyHandlers.discarding()).statusCode());
            assertEquals(204, manager.send(revoke, HttpResponse.BodyHandlers.discarding()).statusCode());
            for (String queue : new String[]{"/kitchen/orders", "/kitchen/assistance"}) {
                problem(send(token, "GET", queue, null, null), 401, "UNAUTHENTICATED");
            }
            assertEquals("ordering-manager-test", db.sql("SELECT revoked_by FROM kitchen_workstation WHERE credential_id = :id")
                    .param("id", id).query(String.class).single());
            get(STAFF_TOKEN, "/kitchen/orders", 200);
        }
    }

    private static JsonNode issueWorkstation(HttpClient manager, String csrf, String label) throws Exception {
        var request = request("/admin/kitchen-workstations", null).header("X-CSRF-TOKEN", csrf)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(object().put("label", label).toString())).build();
        var response = manager.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""));
        return json(response, 201);
    }

    @Test
    void orderConcernIsPrivateVersionedAndRequiresExplicitResolutionAfterHandoff() throws Exception {
        String customer = terminal(true);
        String visit = session(customer, "DINE_IN", 201);
        String order = submitNew(customer, visit, dish());
        String prefix = "/sessions/" + visit;
        var orderBody = get(customer, "/orders/" + order, 200);
        var input = object().put("sessionId", visit).put("type", "ORDER_DELAY")
                .put("orderId", order).put("note", "Could you check our order?");
        UUID key = UUID.randomUUID();
        var opened = json(send(customer, "POST", "/assistance", input, key), 201);
        String id = opened.path("id").asText();
        String action = "/kitchen/assistance/" + id + "/concern";
        assertEquals(orderBody.path("orderNumber"), opened.path("orderNumber"));
        assertEquals(opened, json(send(customer, "POST", "/assistance", input, key), 200));
        problem(send(customer, "POST", "/assistance", input, UUID.randomUUID()), 409, "OPEN_CONCERN_EXISTS");
        problem(send(terminal(true), "GET", prefix + "/assistance", null, null), 404, "NOT_FOUND");
        assertFalse(get(STAFF_TOKEN, "/kitchen/assistance", 200).path("requests").valueStream()
                .anyMatch(request -> id.equals(request.path("id").asText())));
        problem(send(STAFF_TOKEN, "PATCH", action, object().put("action", "ACKNOWLEDGE")
                .put("expectedVersion", 1), null), 403, "FORBIDDEN");
        assertEquals("ACKNOWLEDGED", json(send(HANDOFF_TOKEN, "PATCH", action,
                object().put("action", "ACKNOWLEDGE").put("expectedVersion", 1), null), 200).path("status").asText());
        var response = object().put("action", "RESPOND").put("message", "We are checking.").put("expectedVersion", 2);
        json(send(HANDOFF_TOKEN, "PATCH", action, response, null), 200);
        problem(send(HANDOFF_TOKEN, "PATCH", action, response, null), 409, "VERSION_CONFLICT");
        assertEquals("ESCALATED", json(send(HANDOFF_TOKEN, "PATCH", action,
                object().put("action", "ESCALATE").put("expectedVersion", 3), null), 200).path("status").asText());

        String item = orderBody.at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        assertTrue(statusIs(customer, visit, id, "ESCALATED"));
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff",
                transition("SERVED", 3), null), 200);

        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String password = token();
            kitchenAccount(manager, csrf, "concern-supervisor", "SUPERVISOR", password);
            String supervisor = kitchenSignIn(STAFF_TOKEN, "concern-supervisor", password);
            long billVersion = get(customer, prefix + "/payable-balance", 200).path("billVersion").asLong();
            var payment = json(send(customer, "POST", prefix + "/payments",
                    object().put("method", "CASH").put("expectedBillVersion", billVersion), UUID.randomUUID()), 201);
            var collectedCash = json(send(supervisor, "POST", "/kitchen/cash-payments/" + payment.path("id").asText(),
                    object().put("receivedMinor", payment.path("amountMinor").asLong()).put("expectedVersion", 1), null), 200);
            assertEquals("SUPERVISOR", collectedCash.at("/collection/role").asText());
            assertEquals("SUCCEEDED", collectedCash.path("status").asText());
            assertTrue(collectedCash.hasNonNull("receiptId"));
            json(manager.send(managerPost("/admin/payments/" + payment.path("id").asText() + "/review-cash", csrf,
                    object().put("expectedVersion", 2).put("expectedBillVersion", billVersion)),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertTrue(statusIs(customer, visit, id, "ESCALATED"));
            assertEquals("OPEN", get(customer, prefix, 200).path("status").asText());
            var balance = get(customer, prefix + "/payable-balance", 200);
            assertFalse(balance.path("readyToFinish").asBoolean());
            var finish = object().put("expectedBillVersion", balance.path("billVersion").asLong());
            problem(send(customer, "POST", prefix + "/close", finish, null), 409, "VISIT_NOT_COMPLETE");
            var resolution = object().put("action", "RESOLVE").put("expectedVersion", 4)
                    .put("message", "We confirmed that the order was served.");
            json(send(supervisor, "PATCH", action, resolution, null), 200);
            problem(send(supervisor, "PATCH", action, resolution, null), 409, "VERSION_CONFLICT");
            assertEquals("OPEN", get(customer, prefix, 200).path("status").asText());
            assertTrue(get(customer, prefix + "/payable-balance", 200).path("readyToFinish").asBoolean());
            assertEquals("CLOSED", json(send(customer, "POST", prefix + "/close", finish, null), 200)
                    .path("status").asText());
            assertEquals("CLOSED", get(customer, prefix, 200).path("status").asText());
        }
        var history = get(customer, prefix + "/assistance", 200).at("/requests/0");
        assertEquals("COMPLETED", history.path("status").asText());
        assertEquals("SERVED", history.path("orderStatus").asText());
        assertFalse(history.has("ownerStaffId"));
        assertEquals("We are checking.", history.at("/events/1/message").asText());
        assertEquals(3, history.at("/events/1/version").asLong());
        assertEquals(5, history.at("/events/3/version").asLong());
        assertEquals("RESOLVE", history.at("/events/3/action").asText());
        assertFalse(history.toString().contains("actorStaffId"));
        assertEquals(4L, db.sql("""
                SELECT count(*) FROM assistance_transition WHERE request_id=CAST(:id AS uuid)
                  AND actor_staff_id IS NOT NULL AND occurred_at IS NOT NULL AND concern_action IS NOT NULL
                """).param("id", id).query(Long.class).single());
        assertNotEquals(visit, session(customer, "DINE_IN", 201));
    }

    @Test
    void orderConcernFollowsWaiterTableAndTakeawayCoverageAndReassignment() throws Exception {
        String customer = terminal(true);
        String dineIn = session(customer, "DINE_IN", 201);
        String dineOrder = submitNew(customer, dineIn, dish());
        String pickupCustomer = terminal(true);
        String pickup = session(pickupCustomer, "TAKEAWAY", 201);
        String pickupOrder = submitNew(pickupCustomer, pickup, dish());
        String item = get(pickupCustomer, "/orders/" + pickupOrder, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        db.sql("UPDATE accepted_order SET delay_at=NULL,delayed_override=NULL WHERE id=CAST(:id AS uuid)")
                .param("id", pickupOrder).update();

        var tableConcern = json(send(customer, "POST", "/assistance", object().put("sessionId", dineIn)
                .put("type", "ORDER_ENQUIRY").put("orderId", dineOrder), UUID.randomUUID()), 201);
        var concern = json(send(pickupCustomer, "POST", "/assistance", object().put("sessionId", pickup)
                .put("type", "ORDER_DELAY").put("orderId", pickupOrder), UUID.randomUUID()), 201);
        assertEquals("PREPARING", concern.path("orderStatus").asText());
        assertFalse(concern.path("orderDelayed").asBoolean());
        assertFalse(concern.path("orderRush").asBoolean());
        String id = concern.path("id").asText();
        String path = "/kitchen/assistance/" + id;
        var acknowledgement = object().put("action", "ACKNOWLEDGE").put("expectedVersion", 1);

        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String password = token();
            String waiterId = kitchenAccount(manager, csrf, "concern-service", "WAITER", password);
            kitchenAccount(manager, csrf, "concern-lead", "SUPERVISOR", password);
            String waiter = kitchenSignIn(STAFF_TOKEN, "concern-service", password);
            String supervisor = kitchenSignIn(STAFF_TOKEN, "concern-lead", password);
            assertFalse(get(waiter, "/kitchen/assistance", 200).path("requests").toString()
                    .contains(tableConcern.path("id").asText()));
            var area = object().put("expectedVersion", 1).put("takeawayAllowed", false);
            area.putArray("tableIds").add(TABLE.toString());
            configWrite(manager, csrf, "/service-duty/" + waiterId, area, 200);
            duty(waiter, 8, 2);
            String requests = get(waiter, "/kitchen/assistance", 200).path("requests").toString();
            assertTrue(requests.contains(tableConcern.path("id").asText()));
            assertFalse(requests.contains(id));
            problem(send(waiter, "PATCH", path + "/concern", acknowledgement, null), 409, "WAITER_NOT_AVAILABLE");
            configWrite(manager, csrf, "/service-duty/" + waiterId,
                    area.put("expectedVersion", 3).put("takeawayAllowed", true), 200);
            assertTrue(get(waiter, "/kitchen/assistance", 200).path("requests").toString().contains(id));

            json(send(HANDOFF_TOKEN, "PATCH", path + "/concern", acknowledgement, null), 200);
            var assigned = json(send(supervisor, "POST", path + "/reassign", object().put("waiterId", waiterId)
                    .put("reason", "This Waiter is covering pickup").put("expectedVersion", 2), null), 200);
            assertEquals(waiterId, assigned.path("ownerStaffId").asText());
            var resolution = object().put("action", "RESOLVE").put("message", "We checked at the pickup counter.")
                    .put("expectedVersion", 3);
            problem(send(HANDOFF_TOKEN, "PATCH", path + "/concern", resolution, null), 409, "ASSISTANCE_OWNERSHIP_REQUIRED");
            json(send(waiter, "PATCH", path + "/concern", resolution, null), 200);
        }
        assertTrue(statusIs(pickupCustomer, pickup, id, "COMPLETED"));
        json(send(pickupCustomer, "POST", "/assistance", object().put("sessionId", pickup)
                .put("type", "ORDER_DELAY").put("orderId", pickupOrder).put("note", "Following up"), UUID.randomUUID()), 201);
    }

    @Test
    void javaFxKitchenDiscoversPersistedAssistanceAndCustomerReadsEveryTransition() throws Exception {
        startFx();
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        JsonNode workstation;
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            workstation = issueWorkstation(manager, csrf, "Assistance display");
        }
        String bearer = workstation.path("bearerToken").asText();
        var kitchen = LoopbackKitchenClient.create(server.getWebServer().getPort(), bearer, tls.trust());
        var stage = fx(() -> {
            var window = new Stage();
            window.setScene(new Scene(new ConnectedAssistanceView(kitchen, count -> {}), 800, 560));
            window.show();
            return window;
        });
        try {
            Parent root = stage.getScene().getRoot();
            awaitKitchen(() -> uiText(root, "Assistance synchronizes automatically."));
            var input = object().put("sessionId", session).put("type", "BILL");
            var accepted = json(send(terminal, "POST", "/assistance", input, UUID.randomUUID()), 201);
            String id = accepted.path("id").asText();
            awaitKitchen(() -> uiText(root, id));
            assertFalse(fx(() -> root.lookup("#assistance-action-" + id) instanceof Button));
            problem(send(bearer, "PATCH", "/kitchen/assistance/" + id, transition("ACKNOWLEDGED", 1), null),
                    403, "FORBIDDEN");
            var ack = json(send(HANDOFF_TOKEN, "PATCH", "/kitchen/assistance/" + id,
                    transition("ACKNOWLEDGED", 1), null), 200);
            assertTrue(ack.hasNonNull("ownerStaffId"));
            awaitKitchen(() -> uiText(root, "Acknowledged") && statusIs(terminal, session, id, "ACKNOWLEDGED"));
            json(send(HANDOFF_TOKEN, "PATCH", "/kitchen/assistance/" + id, transition("IN_PROGRESS", 2), null), 200);
            json(send(HANDOFF_TOKEN, "PATCH", "/kitchen/assistance/" + id, transition("COMPLETED", 3), null), 200);
            awaitKitchen(() -> statusIs(terminal, session, id, "COMPLETED") && uiText(root, "Completed"));
            assertEquals(3L, db.sql("""
                    SELECT count(*) FROM assistance_transition
                    WHERE request_id = CAST(:id AS uuid) AND actor_staff_id IS NOT NULL AND occurred_at IS NOT NULL
                    """).param("id", id).query(Long.class).single());
        } finally {
            fx(() -> {
                ((ConnectedAssistanceView) stage.getScene().getRoot()).stop();
                stage.close();
                return null;
            });
            kitchen.stop();
        }
    }

    @Test
    void javaFxChefReviewReleasesHoldAgainstRealBackend() throws Exception {
        startFx();
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        var draft = draft(session, dish());
        draft.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        var persisted = json(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
        String order = persisted.path("id").asText();
        var chef = LoopbackKitchenClient.create(server.getWebServer().getPort(), STAFF_TOKEN, tls.trust());
        chef.signIn("regression-allergy-chef", CHEF_PASSWORD).get(10, TimeUnit.SECONDS);
        chef.startAutomaticRefresh();
        Stage stage = null;
        Runnable remove = () -> {};
        try {
            Supplier<Optional<Ticket>> selected = () -> chef.activeTickets().stream()
                    .filter(ticket -> ticket.reference().equals(order)).findFirst();
            awaitKitchen(() -> selected.get().isPresent());
            var details = fx(() -> new OrderDetails(chef, Clock.systemUTC(), () -> {}));
            remove = chef.onOrdersChanged(() -> Platform.runLater(details::refresh));
            stage = fx(() -> {
                var window = new Stage();
                window.setScene(new Scene(details, 800, 560));
                details.open(selected.get().orElseThrow().id(), "Live Orders");
                window.show();
                return window;
            });
            awaitKitchen(() -> uiText(details, "On hold for Chef allergy review. Do not prepare."));
            fx(() -> {
                Platform.runLater(() -> {
                    var dialog = Window.getWindows().stream().filter(Window::isShowing)
                            .map(window -> window.getScene().getRoot()).filter(DialogPane.class::isInstance)
                            .map(DialogPane.class::cast).findFirst().orElseThrow();
                    var approve = (Button) dialog.lookupButton(ButtonType.OK);
                    assertTrue(approve.isDisabled());
                    var content = (javafx.scene.layout.VBox) dialog.getContent();
                    ((javafx.scene.control.CheckBox) content.getChildren().getLast()).fire();
                    assertFalse(approve.isDisabled());
                    approve.fire();
                });
                button(details, "Approve preparation").fire();
                return null;
            });
            awaitKitchen(() -> selected.get().orElseThrow().items().getFirst().actionable());
            assertTrue(uiText(details, "Responsible Chef: Unassigned"));
            assertEquals("APPROVED_FOR_PREPARATION", get(terminal, "/orders/" + order, 200)
                    .at("/lines/0/allergyReviewStatus").asText());
        } finally {
            remove.run();
            chef.stop();
            if (stage != null) {
                Stage shown = stage;
                fx(() -> { shown.close(); return null; });
            }
        }
    }

    private static void startFx() throws Exception {
        if (fxStarted) return;
        var ready = new CountDownLatch(1);
        Platform.startup(() -> {
            Platform.setImplicitExit(false);
            ready.countDown();
        });
        assertTrue(ready.await(10, TimeUnit.SECONDS));
        fxStarted = true;
    }

    private static <T> T fx(Callable<T> action) throws Exception {
        var task = new FutureTask<>(action);
        Platform.runLater(task);
        return task.get(10, TimeUnit.SECONDS);
    }

    private static boolean uiText(Parent root, String text) {
        try {
            return fx(() -> {
                root.applyCss();
                root.layout();
                return root.lookupAll(".label").stream().map(Label.class::cast)
                        .anyMatch(label -> label.getText().contains(text));
            });
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private static void click(Parent root, String action, String id) throws Exception {
        awaitKitchen(() -> {
            try {
                return fx(() -> {
                    root.applyCss();
                    root.layout();
                    if (!(root.lookup("#assistance-action-" + id) instanceof Button button)
                            || !button.getText().equals(action) || button.isDisabled()) return false;
                    button.fire();
                    return true;
                });
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
    }

    private static Button button(Parent root, String text) {
        root.applyCss();
        root.layout();
        return root.lookupAll(".button").stream().map(Button.class::cast)
                .filter(button -> button.getText().equals(text)).findFirst().orElseThrow();
    }

    @Test
    void waiterDutySurvivesSignOutAndAssistanceCanBeReassigned() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String workstation = issueWorkstation(manager, csrf, "Waiter duty test").path("bearerToken").asText();
            String password = token();
            String firstId = kitchenAccount(manager, csrf, "duty-waiter-a", "WAITER", password);
            String secondId = kitchenAccount(manager, csrf, "duty-waiter-b", "WAITER", password);
            kitchenAccount(manager, csrf, "duty-supervisor", "SUPERVISOR", password);
            String a = kitchenSignIn(workstation, "duty-waiter-a", password);
            String b = kitchenSignIn(workstation, "duty-waiter-b", password);
            String supervisor = kitchenSignIn(workstation, "duty-supervisor", password);
            assertFalse(get(a, "/kitchen/staff-duty", 200).path("onDuty").asBoolean());
            var assign = object().put("expectedVersion", 1);
            assign.putArray("tableIds").add(TABLE.toString());
            configWrite(manager, csrf, "/service-duty/" + firstId, assign, 200);
            String customer = terminal(true);
            String visit = session(customer, "DINE_IN", 201);
            var submitted = json(send(customer, "POST", "/assistance", object().put("sessionId", visit).put("type", "WAITER"),
                    UUID.randomUUID()), 201);
            String path = "/kitchen/assistance/" + submitted.path("id").asText();
            var ack = transition("ACKNOWLEDGED", 1);
            problem(send(a, "PATCH", path, ack, null), 409, "WAITER_NOT_AVAILABLE");
            problem(send(workstation, "PATCH", path, ack, null), 403, "FORBIDDEN");
            assertTrue(duty(a, 8, 2).path("onDuty").asBoolean());
            db.sql("UPDATE staff_account SET waiter_all_tables=true WHERE id=CAST(:id AS uuid)").param("id",secondId).update();
            assertTrue(duty(b, 4, 1).path("onDuty").asBoolean());
            var left = client.sendAsync(http(a, "PATCH", path, ack, null), HttpResponse.BodyHandlers.ofString());
            var right = client.sendAsync(http(b, "PATCH", path, ack, null), HttpResponse.BodyHandlers.ofString());
            var ra = left.get(10, TimeUnit.SECONDS);
            var rb = right.get(10, TimeUnit.SECONDS);
            boolean aWon = ra.statusCode() == 200;
            json(aWon ? ra : rb, 200);
            problem(aWon ? rb : ra, 409, "VERSION_CONFLICT");
            String winner = aWon ? a : b;
            String replacement = aWon ? b : a;
            String winnerId = aWon ? firstId : secondId;
            String replacementId = aWon ? secondId : firstId;
            int winnerVersion = aWon ? 3 : 2;
            db.sql("UPDATE kitchen_staff_session SET expires_at=now()-interval '1 second' WHERE token_sha256=:hash")
                    .param("hash", digest(winner)).update();
            assertEquals(401, send(winner, "GET", "/kitchen/staff-duty", null, null).statusCode());
            winner = kitchenSignIn(workstation, aWon ? "duty-waiter-a" : "duty-waiter-b", password);
            assertTrue(get(winner, "/kitchen/staff-duty", 200).path("onDuty").asBoolean());
            assertFalse(duty(winner, 0, winnerVersion).path("onDuty").asBoolean());
            problem(send(replacement, "PATCH", path, transition("IN_PROGRESS", 2), null), 409, "ASSISTANCE_OWNERSHIP_REQUIRED");
            var reassigned = json(send(supervisor, "POST", path + "/reassign", object().put("waiterId", replacementId)
                    .put("expectedVersion", 2).put("reason", "Shift coverage"), null), 200);
            assertEquals(replacementId, reassigned.path("ownerStaffId").asText());
            assertEquals("ACKNOWLEDGED", reassigned.path("status").asText());
            json(send(replacement, "PATCH", path, transition("IN_PROGRESS", 3), null), 200);
            json(send(replacement, "PATCH", path, transition("COMPLETED", 4), null), 200);
            assertEquals("COMPLETED", assistanceState(customer, visit, submitted.path("id").asText()));
            assertEquals(2L, db.sql("SELECT count(*) FROM staff_duty_audit WHERE staff_id=:staff")
                    .param("staff", UUID.fromString(winnerId)).query(Long.class).single());
        }
    }

    private static JsonNode duty(String personal, int hours, long version) throws Exception {
        return json(send(personal, "PATCH", "/kitchen/staff-duty",
                object().put("hours", hours).put("expectedVersion", version), null), 200);
    }

    private static String assistanceState(String terminal, String session, String id) throws Exception {
        var requests = get(terminal, "/sessions/" + session + "/assistance", 200).path("requests");
        for (JsonNode request : requests) if (request.path("id").asText().equals(id)) return request.path("status").asText();
        return "";
    }

    private static boolean statusIs(String terminal, String session, String id, String state) {
        try {
            return assistanceState(terminal, session, id).equals(state);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    @Test
    void runningKitchenAdapterDiscoversCommittedOrdersAndReconcilesExternalPreparationChanges() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        UUID dish = dish();
        var kitchen = LoopbackKitchenClient.create(server.getWebServer().getPort(), PREP_TOKEN, tls.trust());
        try {
            kitchen.startAutomaticRefresh();
            awaitKitchen(() -> kitchen.status() == KitchenSync.Status.CONNECTED);

            String orderId = submitNew(terminal, session, dish);
            var id = UUID.fromString(orderId);
            Supplier<Optional<Ticket>> matching = () ->
                    kitchen.activeTickets().stream().filter(order -> order.server().id().equals(id)).findFirst();
            awaitKitchen(() -> matching.get().isPresent());
            Ticket ticket = matching.get().orElseThrow();
            assertEquals(session, ticket.server().sessionId().toString());
            String itemId = ticket.items().getFirst().server().id().toString();
            assertEquals(Ticket.Status.RECEIVED, ticket.status());

            patch(itemId, "PREPARING", 1, 200);
            awaitKitchen(() -> matching.get().orElseThrow().status() == Ticket.Status.PREPARING);
            Ticket preparing = matching.get().orElseThrow();
            assertEquals("PREPARING", get(terminal, "/orders/" + orderId, 200).path("status").asText());
            assertEquals(2, preparing.items().getFirst().server().version());

            kitchen.advanceItem(preparing.id(), preparing.items().getFirst());
            awaitKitchen(() -> matching.get().orElseThrow().status() == Ticket.Status.READY);
            JsonNode customer = get(terminal, "/orders/" + orderId, 200);
            Ticket ready = matching.get().orElseThrow();
            assertEquals("READY", customer.path("status").asText());
            assertEquals(ready.server().version(), customer.path("version").asLong());
            assertEquals(itemId, customer.at("/lines/0/id").asText());
            assertEquals(3, ready.items().getFirst().server().version());
            assertEquals("READY", ticket(orderId).at("/order/status").asText());
            assertEquals(1L, db.sql("SELECT count(*) FROM accepted_order_item WHERE id = CAST(:id AS uuid)")
                    .param("id", itemId).query(Long.class).single());
        } finally {
            kitchen.stop();
        }
    }

    private static void awaitKitchen(BooleanSupplier completed) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();
        while (System.nanoTime() < deadline) {
            if (completed.getAsBoolean()) return;
            Thread.sleep(20);
        }
        fail("Kitchen did not observe the persisted change");
    }

    @Test
    void upgradesV5AndPersistsOneOrderThroughReadyWithImmutablePriceAndReplay() throws Exception {
        assertEquals("V5 historical branding", db.sql("SELECT name FROM restaurant_settings WHERE id = 1")
                .query(String.class).single());
        String terminal = terminal(true);
        UUID dish = dish();
        assertEquals("07", get(terminal, "/device", 200).at("/table/displayNumber").asText());
        String session = session(terminal, "DINE_IN", 201);
        assertEquals(session, session(terminal, "DINE_IN", 200));
        assertEquals(session, get(terminal, "/sessions/" + session, 200).path("id").asText());

        ObjectNode draft = draft(session, dish);
        String group = legacyId(dish + "/group/", "sweetener");
        ((ObjectNode) draft.withArray("lines").get(0)).withArray("selections").addObject().put("groupId", group)
                .putArray("optionIds").add(legacyId(group + "/option/", "honey"));
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        assertEquals(22025, quote.at("/lines/0/extendedMinor").asLong());
        ObjectNode body = submitBody(draft, quote);
        UUID key = UUID.randomUUID();
        JsonNode accepted = json(send(terminal, "POST", "/orders", body, key), 201);
        problem(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null),
                409, "SESSION_MODE_CONFLICT");
        String order = accepted.path("id").asText();
        String item = accepted.at("/lines/0/id").asText();
        assertEquals("RECEIVED", accepted.path("status").asText());
        assertEquals(1L, db.sql("SELECT count(*) FROM accepted_order WHERE session_id = CAST(:id AS uuid)")
                .param("id", session).query(Long.class).single());
        assertEquals("Honey", db.sql("""
                SELECT pricing #>> '{options,0,name}' FROM accepted_order_item WHERE id = CAST(:id AS uuid)
                """).param("id", item).query(String.class).single());
        assertEquals(22025L, db.sql("""
                SELECT (pricing ->> 'extendedMinor')::bigint FROM accepted_order_item WHERE id = CAST(:id AS uuid)
                """).param("id", item).query(Long.class).single());

        JsonNode ticket = ticket(order);
        assertEquals("Table 07", ticket.path("serviceDestination").asText());
        assertEquals(item, ticket.at("/order/lines/0/id").asText());
        assertEquals("PREPARING", patch(item, "PREPARING", 1, 200).at("/order/status").asText());
        assertEquals("PREPARING", get(terminal, "/orders/" + order, 200).at("/lines/0/preparationStatus").asText());
        problem(send(PREP_TOKEN, "PATCH", itemPath(item), transition("READY", 1), null), 409, "VERSION_CONFLICT");
        assertEquals("READY", patch(item, "READY", 2, 200).at("/order/status").asText());
        problem(send(PREP_TOKEN, "PATCH", itemPath(item), transition("SERVED", 3), null), 409, "INVALID_TRANSITION");
        assertEquals("READY", get(terminal, "/orders/" + order, 200).path("status").asText());
        assertEquals("READY", ticket(order).at("/order/status").asText());
        assertEquals("READY", get(terminal, "/sessions/" + session + "/orders", 200).at("/orders/0/status").asText());
        assertEquals(22025L, get(terminal, "/sessions/" + session + "/bill", 200).at("/totals/totalMinor").asLong());
        assertEquals(3L, db.sql("SELECT count(*) FROM ordering_outbox WHERE order_id = CAST(:id AS uuid)")
                .param("id", order).query(Long.class).single());

        db.sql("UPDATE ordering_quote SET expires_at = now() - interval '1 second' WHERE id = CAST(:id AS uuid)")
                .param("id", body.path("quoteId").asText()).update();
        db.sql("UPDATE catalog_item SET price = 999.99 WHERE id = :id").param("id", dish).update();
        var replay = json(send(terminal, "POST", "/orders", body, key), 200);
        assertEquals(canonical(accepted).toString(), canonical(replay).toString());
        assertEquals(22025L, get(terminal, "/orders/" + order, 200).at("/totals/totalMinor").asLong());
        body.withArray("lines").get(0).withObject("/allergy").put("kind", "UNREVIEWED");
        problem(send(terminal, "POST", "/orders", body, key), 409, "IDEMPOTENCY_CONFLICT");
        assertEquals(1L, db.sql("SELECT count(*) FROM accepted_order WHERE session_id = CAST(:id AS uuid)")
                .param("id", session).query(Long.class).single());
    }

    @Test
    void enforcesBearerScopesTerminalOwnershipAndAdminCookieIsolation() throws Exception {
        String terminal = terminal(false);
        problem(send(terminal, "POST", "/sessions", object().put("mode", "DINE_IN"), null), 409, "DEVICE_UNASSIGNED");
        String session = session(terminal, "TAKEAWAY", 201);
        assertTrue(get(terminal, "/sessions/" + session, 200).hasNonNull("pickupReference"));
        problem(send(terminal(true), "GET", "/sessions/" + session, null, null), 404, "NOT_FOUND");
        problem(send(terminal, "GET", "/kitchen/orders", null, null), 403, "FORBIDDEN");
        problem(send(STAFF_TOKEN, "GET", "/device", null, null), 403, "FORBIDDEN");
        problem(send(null, "GET", "/device", null, null), 401, "UNAUTHENTICATED");
        problem(send(token(), "GET", "/device", null, null), 401, "UNAUTHENTICATED");
        assertEquals(401, send(STAFF_TOKEN, "GET", "/admin/dashboard", null, null).statusCode());
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString());
            String form = "username=ordering-manager-test&password="
                    + URLEncoder.encode(MANAGER_PASSWORD, StandardCharsets.UTF_8);
            var login = request("/admin/login", null).header("X-CSRF-TOKEN", csrf.body())
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build();
            assertEquals(204, manager.send(login, HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(200, manager.send(request("/admin/dashboard", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            problem(manager.send(request("/kitchen/orders", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 401, "UNAUTHENTICATED");
        }
        db.sql("UPDATE ordering_credential SET revoked_at = now() WHERE token_sha256 = :hash")
                .param("hash", digest(terminal)).update();
        problem(send(terminal, "GET", "/device", null, null), 401, "UNAUTHENTICATED");
    }

    @Test
    void allergyDisclosureHoldsPreparationAndPriceChangesRequireNewQuote() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        UUID dish = dish();
        ObjectNode draft = draft(session, dish);
        draft.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        db.sql("UPDATE catalog_item SET price = 211.25 WHERE id = :id").param("id", dish).update();
        problem(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 409, "PRICE_CHANGED");
        quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        var accepted = json(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
        String item = accepted.at("/lines/0/id").asText();
        assertEquals("PENDING_ALLERGY_REVIEW", accepted.at("/lines/0/allergyReviewStatus").asText());
        assertTrue(accepted.at("/lines/0/allergyRisk/ingredientMatches").isEmpty());
        assertTrue(accepted.at("/lines/0/allergyRisk/unresolved").asBoolean());
        assertEquals("RECEIVED", ticket(accepted.path("id").asText()).at("/order/status").asText());
        problem(send(PREP_TOKEN, "PATCH", itemPath(item), transition("PREPARING", 1), null), 409, "REVIEW_REQUIRED");
        problem(send(PREP_TOKEN, "PATCH", itemPath(item), transition("READY", 1), null), 409, "REVIEW_REQUIRED");
        assertEquals("RECEIVED", get(terminal, "/orders/" + accepted.path("id").asText(), 200)
                .at("/lines/0/preparationStatus").asText());
    }

    @Test
    void catalogCrossContactRemainsAdvisoryAndAcceptedSafetyEvidenceDoesNotChange() throws Exception {
        String customer = terminal(true);
        String visit = session(customer, "DINE_IN", 201);
        UUID menu = dish();
        db.sql("""
                UPDATE catalog_item SET safety_review='{"ingredientsReviewed":true,"allergensReviewed":true,
                  "crossContactReviewed":true,"optionsReviewed":true,"crossContact":["SOY"],
                  "verifiedBy":"manager-fixture","verifiedAt":"2026-01-01T00:00:00Z","verifiedVersion":1,"stale":false}'
                WHERE id=:id
                """).param("id", menu).update();
        var draft = draft(visit, menu);
        draft.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var quote = json(send(customer, "POST", "/order-quotes", draft, null), 200);
        var order = json(send(customer, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
        assertEquals("VERIFIED", order.at("/lines/0/allergyRisk/catalogSafety/status").asText());
        assertEquals("SOY", order.at("/lines/0/allergyRisk/crossContactMatches/0").asText());
        assertEquals("PENDING_ALLERGY_REVIEW", order.at("/lines/0/allergyReviewStatus").asText());
        db.sql("UPDATE catalog_item SET allergens='[\"SOY\"]',edit_version=2 WHERE id=:id")
                .param("id", menu).update();
        problem(send(customer, "POST", "/order-quotes", draft, null), 422, "ALLERGEN_CONFLICT");
        var retained = get(customer, "/orders/" + order.path("id").asText(), 200);
        assertEquals(order.at("/lines/0/allergyRisk"), retained.at("/lines/0/allergyRisk"));
        assertEquals("PENDING_ALLERGY_REVIEW", retained.at("/lines/0/allergyReviewStatus").asText());
    }

    @Test
    void rejectsIngredientAndSelectedOptionAllergensOnQuoteAndRevalidatesAtSubmission() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        UUID dish = dish();
        ObjectNode draft = draft(session, dish);
        draft.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("MILK");
        var conflict = send(terminal, "POST", "/order-quotes", draft, null);
        problem(conflict, 422, "ALLERGEN_CONFLICT");
        assertEquals("/lines/0", parse(conflict.body()).at("/violations/0/pointer").asText());
        draft.withObject("/visitAllergy").putArray("allergens").add("EGGS");
        String group = legacyId(dish + "/group/", "sweetener");
        ((ObjectNode) draft.withArray("lines").get(0)).withArray("selections").addObject()
                .put("groupId", group).putArray("optionIds").add(legacyId(group + "/option/", "honey"));
        JsonNode quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        db.sql("""
                UPDATE catalog_item SET source_details='{"reportedChoiceAllergens":{"honey":["EGGS"]}}' WHERE id=:id
                """).param("id", dish).update();
        var reported = send(terminal, "POST", "/order-quotes", draft, null);
        problem(reported, 422, "ALLERGEN_CONFLICT");
        assertEquals("A selected option has an unverified report involving these declared allergens: EGGS.",
                parse(reported.body()).at("/violations/0/message").asText());
        assertEquals("/lines/0/selections/0/optionIds/0", parse(reported.body()).at("/violations/0/pointer").asText());
        assertEquals("UNVERIFIED_OPTION_REPORT", parse(reported.body()).at("/violations/0/allergySource").asText());
        problem(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 422, "ALLERGEN_CONFLICT");
        var unselected = draft.deepCopy();
        ((ObjectNode) unselected.withArray("lines").get(0)).withArray("selections").removeAll();
        json(send(terminal, "POST", "/order-quotes", unselected, null), 200);
        db.sql("""
                UPDATE catalog_item SET customization_groups =
                    jsonb_set(customization_groups, '{0,choices,0,allergens}', '["EGGS"]') WHERE id = :id
                """).param("id", dish).update();
        var known = send(terminal, "POST", "/order-quotes", draft, null);
        problem(known, 422, "ALLERGEN_CONFLICT");
        assertEquals("Catalog ingredient or option conflicts with declared allergens: EGGS.",
                parse(known.body()).at("/violations/0/message").asText());
        assertEquals("CATALOG", parse(known.body()).at("/violations/0/allergySource").asText());
        assertEquals("EGGS", parse(known.body()).at("/violations/0/allergens/0").asText());
        assertEquals(1, parse(known.body()).path("violations").size());
        problem(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 422, "ALLERGEN_CONFLICT");
        var two = draft.deepCopy();
        var second = ((ObjectNode) two.at("/lines/0")).deepCopy().put("clientLineId", UUID.randomUUID().toString());
        two.withArray("lines").add(second);
        var visitWide = send(terminal, "POST", "/order-quotes", two, null);
        problem(visitWide, 422, "ALLERGEN_CONFLICT");
        assertEquals("/lines/1/selections/0/optionIds/0", parse(visitWide.body()).at("/violations/1/pointer").asText());
        ((ObjectNode) two).set("visitAllergy", none());
        ((ObjectNode) two.at("/lines/0")).withObject("/allergy").put("kind", "DISCLOSED").putArray("allergens").add("EGGS");
        var itemOnly = send(terminal, "POST", "/order-quotes", two, null);
        problem(itemOnly, 422, "ALLERGEN_CONFLICT");
        assertEquals(1, parse(itemOnly.body()).path("violations").size());
    }

    @Test
    void chefApprovalAndDeclinePreserveSnapshotsAndAllowOtherItemsToFinish() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        UUID dish = dish();
        ObjectNode draft = draft(session, dish);
        draft.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        draft.withArray("lines").add(draft(session, dish).at("/lines/0"));
        JsonNode quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        JsonNode accepted = json(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201);
        String first = accepted.at("/lines/0/id").asText();
        String second = accepted.at("/lines/1/id").asText();
        String order = accepted.path("id").asText();
        problem(review(STAFF_TOKEN, first, "APPROVE", 1), 403, "FORBIDDEN");
        problem(send(PREP_TOKEN, "PATCH", itemPath(first), transition("PREPARING", 1), null), 409, "REVIEW_REQUIRED");
        var approved = json(send(CHEF_TOKEN, "POST", "/kitchen/items/" + first + "/allergy-review",
                object().put("decision", "APPROVE").put("expectedVersion", 1), null), 200);
        problem(send(CHEF_TOKEN, "POST", "/kitchen/items/" + second + "/allergy-review",
                object().put("decision", "DECLINE").put("expectedVersion", 1).put("reason", "  "), null),
                400, "BAD_REQUEST");
        assertEquals("APPROVED_FOR_PREPARATION", approved.at("/order/lines/0/allergyReviewStatus").asText());
        assertFalse(approved.at("/order/lines/0/allergyRisk/unresolved").asBoolean());
        problem(review(CHEF_TOKEN, first, "APPROVE", 1), 409, "VERSION_CONFLICT");
        patch(first, "PREPARING", 2, 200);
        patch(first, "READY", 3, 200);
        var mixed = get(terminal, "/orders/" + order, 200);
        assertEquals("PREPARING", mixed.path("status").asText());
        assertEquals("READY", mixed.at("/lines/0/preparationStatus").asText());
        assertEquals("PENDING_ALLERGY_REVIEW", mixed.at("/lines/1/allergyReviewStatus").asText());
        var servedClearLine = json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff",
                transition("SERVED", mixed.path("version").asInt()), null), 200);
        assertEquals("PREPARING", servedClearLine.at("/order/status").asText());
        assertEquals(1, servedClearLine.at("/order/lines/0/quantityProgress/handedOff").asInt());
        assertEquals("PENDING_ALLERGY_REVIEW",
                servedClearLine.at("/order/lines/1/allergyReviewStatus").asText());
        assertEquals(0, db.sql("SELECT count(*) FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                .param("id", order).query(Integer.class).single());
        String paymentPath = "/sessions/" + session;
        var heldBill = get(terminal, paymentPath + "/payable-balance", 200);
        var cash = object().put("method", "CASH").put("expectedBillVersion", heldBill.path("billVersion").asLong());
        problem(send(terminal, "POST", paymentPath + "/payments", cash, UUID.randomUUID()), 409, "CHEF_DECISION_PENDING");
        var declined = json(review(CHEF_TOKEN, second, "DECLINE", 1), 200);
        assertEquals("SERVED", declined.at("/order/status").asText());
        assertFalse(declined.at("/order/lines/1/billable").asBoolean());
        assertEquals("CANCELLED", declined.at("/order/lines/1/preparationStatus").asText());
        assertEquals(21025, declined.at("/order/lines/1/pricing/extendedMinor").asLong());
        assertEquals(21025, get(terminal, "/sessions/" + session + "/bill", 200).at("/totals/totalMinor").asLong());
        assertEquals("DECLINED", get(terminal, "/orders/" + order, 200).at("/lines/1/allergyReviewStatus").asText());
        problem(review(CHEF_TOKEN, second, "DECLINE", 1), 409, "VERSION_CONFLICT");
        problem(review(CHEF_TOKEN, second, "DECLINE", 2), 409, "INVALID_TRANSITION");
        var waiterTicket = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("recentHandoffs").valueStream()
                .filter(ticket -> order.equals(ticket.at("/order/id").asText())).findFirst().orElseThrow();
        assertEquals("DECLINED", waiterTicket.at("/order/lines/1/allergyReviewStatus").asText());
        assertFalse(waiterTicket.toString().contains("Private fixture reason"));
        assertTrue(waiterTicket.at("/order/lines/1/allergy/allergens").isEmpty());
        assertFalse(declined.toString().contains("Private fixture reason"));
        assertEquals(2L, db.sql("""
                SELECT count(*) FROM order_item_allergy_review r JOIN ordering_credential c ON c.id = r.reviewer_id
                WHERE c.token_sha256 = :hash AND r.affected_quantity = 1 AND r.reviewer_staff_id IS NOT NULL
                    AND ((r.item_id = CAST(:first AS uuid) AND r.decision='APPROVE' AND r.reason='')
                      OR (r.item_id = CAST(:second AS uuid) AND r.decision='DECLINE' AND r.reason='Private fixture reason'))
                """).param("hash", digest(CHEF_RAW)).param("first", first).param("second", second)
                .query(Long.class).single());
        assertEquals("SERVED", get(terminal, "/orders/" + order, 200).path("status").asText());
        assertEquals(1, db.sql("SELECT count(*) FROM order_handoff WHERE order_id=CAST(:id AS uuid)")
                .param("id", order).query(Integer.class).single());
        String prefix = "/sessions/" + session;
        long billVersion = get(terminal, prefix + "/payable-balance", 200).path("billVersion").asLong();
        var payment = json(send(terminal, "POST", prefix + "/payments", object().put("method", "CASH")
                .put("expectedBillVersion", billVersion), UUID.randomUUID()), 201);
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            collectManagerCash(manager, csrf, payment.path("id").asText());
            var settled = json(manager.send(managerPost("/admin/payments/" + payment.path("id").asText()
                    + "/review-cash", csrf, object().put("expectedVersion", 2).put("expectedBillVersion", billVersion)),
                    HttpResponse.BodyHandlers.ofString()), 200);
            var receipt = get(terminal, prefix + "/receipts/" + settled.path("receiptId").asText(), 200);
            assertEquals(21025, receipt.path("amountMinor").asLong());
            assertEquals(1, receipt.path("lines").size());
            assertEquals(first, receipt.at("/lines/0/itemId").asText());
            problem(review(CHEF_TOKEN, second, "DECLINE", 2), 409, "ALREADY_SETTLED");
            assertEquals(receipt, get(terminal, prefix + "/receipts/" + settled.path("receiptId").asText(), 200));
        }
    }

    @Test
    void allDeclinedOrderIsRetainedWithoutPaymentAndAllowsAnAlternative() throws Exception {
        String customer = terminal(true);
        String visit = session(customer, "DINE_IN", 201);
        var draft = draft(visit, dish());
        ((ObjectNode) draft.at("/lines/0")).withObject("/allergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var quoted = json(send(customer, "POST", "/order-quotes", draft, null), 200);
        var placed = json(send(customer, "POST", "/orders", submitBody(draft, quoted), UUID.randomUUID()), 201);
        String order = placed.path("id").asText();
        String line = placed.at("/lines/0/id").asText();
        problem(review(STAFF_TOKEN, line, "DECLINE", 1), 403, "FORBIDDEN");
        var declined = json(review(CHEF_TOKEN, line, "DECLINE", 1), 200);
        assertEquals("CANCELLED", declined.at("/order/status").asText());
        problem(send(PREP_TOKEN, "POST", "/kitchen/items/" + line + "/ownership",
                object().put("action", "CLAIMED").put("expectedVersion", 2), null), 409, "INVALID_TRANSITION");
        problem(send(PREP_TOKEN, "PATCH", itemPath(line), transition("PREPARING", 2), null), 409, "REVIEW_REQUIRED");
        problem(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff",
                transition("SERVED", declined.at("/order/version").asInt()), null), 409, "INVALID_TRANSITION");
        var read = get(customer, "/orders/" + order, 200);
        assertEquals("DECLINED", read.at("/lines/0/allergyReviewStatus").asText());
        assertFalse(read.at("/lines/0/billable").asBoolean());
        assertFalse(read.toString().contains("Private fixture reason"));
        assertTrue(get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("tickets").valueStream()
                .noneMatch(ticket -> order.equals(ticket.at("/order/id").asText())));
        var recent = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("recentHandoffs").valueStream()
                .filter(ticket -> order.equals(ticket.at("/order/id").asText())).findFirst().orElseThrow();
        assertEquals("CANCELLED", recent.at("/order/status").asText());
        assertEquals("DECLINED", recent.at("/order/lines/0/allergyReviewStatus").asText());
        assertFalse(recent.toString().contains("Private fixture reason"));
        var history = get(HANDOFF_TOKEN, "/kitchen/history", 200).path("tickets").valueStream()
                .filter(ticket -> order.equals(ticket.at("/order/id").asText())).findFirst().orElseThrow();
        assertEquals("DECLINED", history.at("/order/lines/0/allergyReviewStatus").asText());
        assertFalse(history.toString().contains("Private fixture reason"));
        String base = "/sessions/" + visit;
        assertEquals(0, get(customer, base + "/bill", 200).at("/totals/totalMinor").asLong());
        var bill = get(customer, base + "/payable-balance", 200);
        problem(send(customer, "POST", base + "/payments", object().put("method", "CASH")
                .put("expectedBillVersion", bill.path("billVersion").asLong()), UUID.randomUUID()), 409, "NOTHING_DUE");
        problem(send(customer, "POST", base + "/orders/" + order + "/items/" + line + "/feedback",
                object().put("rating", 5), UUID.randomUUID()), 422, "REVIEW_NOT_ELIGIBLE");
        assertNotEquals(order, submitNew(customer, visit, dish()));
        assertEquals("CANCELLED", get(customer, "/orders/" + order, 200).path("status").asText());
        String resetTerminal = terminal(true);
        String resetVisit = session(resetTerminal, "DINE_IN", 201);
        var heldDraft = draft(resetVisit, dish());
        ((ObjectNode) heldDraft.at("/lines/0")).withObject("/allergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var heldQuote = json(send(resetTerminal, "POST", "/order-quotes", heldDraft, null), 200);
        var heldOrder = json(send(resetTerminal, "POST", "/orders", submitBody(heldDraft, heldQuote), UUID.randomUUID()), 201);
        json(review(CHEF_TOKEN, heldOrder.at("/lines/0/id").asText(), "DECLINE", 1), 200);
        String resetPath = "/sessions/" + resetVisit;
        var resetBalance = get(resetTerminal, resetPath + "/payable-balance", 200);
        assertEquals("CLOSED", json(send(resetTerminal, "POST", resetPath + "/close",
                object().put("intent", "START_NEW_CUSTOMER")
                        .put("expectedBillVersion", resetBalance.path("billVersion").asLong()), null), 200).path("status").asText());
    }

    private static HttpResponse<String> review(String token, String item, String decision, int version) throws Exception {
        return send(token, "POST", "/kitchen/items/" + item + "/allergy-review",
                object().put("decision", decision).put("reason", "Private fixture reason").put("expectedVersion", version), null);
    }

    @Test
    void concurrentReplayCommitsOneOrderAndCursorsBoundThePages() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        UUID dish = dish();
        ObjectNode draft = draft(session, dish);
        ObjectNode body = submitBody(draft, json(send(terminal, "POST", "/order-quotes", draft, null), 200));
        UUID key = UUID.randomUUID();
        var first = client.sendAsync(http(terminal, "POST", "/orders", body, key), HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(http(terminal, "POST", "/orders", body, key), HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(first, second).join();
        var replies = java.util.List.of(first.join(), second.join());
        assertEquals(1, replies.stream().filter(reply -> reply.statusCode() == 201).count());
        var other = replies.stream().filter(reply -> reply.statusCode() != 201).findFirst().orElseThrow();
        if (other.statusCode() != 200) {
            problem(other, 409, "IDEMPOTENCY_IN_PROGRESS");
        }
        json(send(terminal, "POST", "/orders", body, key), 200);
        assertEquals(1L, db.sql("SELECT count(*) FROM accepted_order WHERE session_id = CAST(:id AS uuid)")
                .param("id", session).query(Long.class).single());

        String secondOrder = submitNew(terminal, session, dish);
        String history = "/sessions/" + session + "/orders?limit=1";
        var page = get(terminal, history, 200);
        assertTrue(page.hasNonNull("nextCursor"));
        String thirdOrder = submitNew(terminal, session, dish);
        var finalPage = get(terminal, history + "&cursor=" + page.path("nextCursor").asText(), 200);
        assertEquals(secondOrder, finalPage.at("/orders/0/id").asText());
        assertTrue(finalPage.path("nextCursor").isNull());
        assertEquals(3, get(terminal, "/sessions/" + session + "/bill", 200).path("orders").size());
        var kitchenIds = new HashSet<String>();
        String cursor = null;
        do {
            var kitchen = get(STAFF_TOKEN, "/kitchen/orders?limit=1" + (cursor == null ? "" : "&cursor=" + cursor), 200);
            assertTrue(kitchenIds.add(kitchen.at("/tickets/0/order/id").asText()));
            cursor = kitchen.path("nextCursor").isNull() ? null : kitchen.path("nextCursor").asText();
        } while (cursor != null);
        assertTrue(kitchenIds.containsAll(java.util.List.of(secondOrder, thirdOrder)));
        problem(send(STAFF_TOKEN, "GET", "/kitchen/orders?cursor=" + page.path("nextCursor").asText(), null, null),
                400, "BAD_REQUEST");
    }

    @Test
    void dineInPaymentRequiresServiceAtInitiationAndAtCashConfirmation() throws Exception {
        String terminal = terminal(true);
        String visit = session(terminal, "DINE_IN", 201);
        String path = "/sessions/" + visit;
        String order = submitNew(terminal, visit, dish());
        var balance = get(terminal, path + "/payable-balance", 200);
        long bill = balance.path("billVersion").asLong();
        assertTrue(balance.path("outstandingMinor").asLong() > 0);
        assertTrue(balance.path("blockedReasons").toString().contains("HANDOFF_REQUIRED"));
        var request = object().put("method", "CASH").put("expectedBillVersion", bill);
        problem(send(terminal, "POST", path + "/payments", request, UUID.randomUUID()), 409, "HANDOFF_REQUIRED");
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        problem(send(terminal, "POST", path + "/payments", request, UUID.randomUUID()), 409, "HANDOFF_REQUIRED");
        patch(item, "READY", 2, 200);
        problem(send(terminal, "POST", path + "/payments", request, UUID.randomUUID()), 409, "HANDOFF_REQUIRED");
        assertEquals("OPEN", get(terminal, path, 200).path("status").asText());

        // Model a pending attempt created by the previous release before service.
        String attempt = UUID.randomUUID().toString();
        long amount = balance.path("outstandingMinor").asLong();
        db.sql("""
                INSERT INTO payment_attempt(id,session_id,idempotency_key,method,status,bill_version,amount_minor,currency,snapshot)
                VALUES (CAST(:id AS uuid),CAST(:visit AS uuid),CAST(:id AS uuid),'CASH','PENDING',:bill,:amount,'KES','{}'::jsonb)
                """).param("id", attempt).param("visit", visit).param("bill", bill).param("amount", amount).update();
        String cash = "/kitchen/cash-payments/" + attempt;
        var tender = object().put("expectedVersion", 1).put("receivedMinor", amount);
        problem(send(HANDOFF_TOKEN, "POST", cash, tender, null), 409, "HANDOFF_REQUIRED");
        assertEquals(0, db.sql("SELECT count(*) FROM cash_collection WHERE payment_id=CAST(:id AS uuid)")
                .param("id", attempt).query(Integer.class).single());
        db.sql("UPDATE payment_attempt SET status='CANCELLED' WHERE id=CAST(:id AS uuid)").param("id", attempt).update();
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
        assertFalse(get(terminal, path + "/payable-balance", 200).path("readyToFinish").asBoolean());
        var payment = json(send(terminal, "POST", path + "/payments", request, UUID.randomUUID()), 201);
        var paid = json(send(HANDOFF_TOKEN, "POST", "/kitchen/cash-payments/" + payment.path("id").asText(), tender, null), 200);
        assertEquals("SUCCEEDED", paid.path("status").asText());
        assertTrue(get(terminal, path + "/payable-balance", 200).path("readyToFinish").asBoolean());
        assertEquals("OPEN", get(terminal, path, 200).path("status").asText());
        assertEquals("CLOSED", json(send(terminal, "POST", path + "/close",
                object().put("expectedBillVersion", bill + 1), null), 200).path("status").asText());
    }

    @Test
    void pickupDisplayUsesVerifiedHttpsThroughLocalhostSan() throws Exception {
        var url = URI.create("https://localhost:" + server.getWebServer().getPort() + "/api/v1/takeaway-display");
        var response = client.send(HttpRequest.newBuilder(url).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertTrue(response.sslSession().isPresent());
        assertEquals(3, parse(response.body()).size());
    }

    @Test
    void darajaTakeawayReconcilesOnceAndNeverCollectsCash() throws Exception {
        var gateway = server.getBean(DarajaGateway.class);
        try {
            org.mockito.Mockito.when(gateway.enabled()).thenReturn(true);
            org.mockito.Mockito.when(gateway.accessToken()).thenReturn("fixture-access");
            var provider = object().put("CheckoutRequestID", "ws_fixture_checkout").put("MerchantRequestID", "fixture-merchant");
            org.mockito.Mockito.when(gateway.initiate(org.mockito.ArgumentMatchers.eq("fixture-access"),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("254700000000"),
                    org.mockito.ArgumentMatchers.eq(42100L))).thenReturn(provider.deepCopy().put("ResponseCode", "0"));
            org.mockito.Mockito.when(gateway.query("ws_fixture_checkout"))
                    .thenThrow(new java.io.IOException("Fixture transport error"))
                    .thenReturn(provider.deepCopy().put("ResultCode", 0).put("MpesaReceiptNumber", "SBXTAKE0123"));

            String terminal = terminal(true);
            String session = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201)
                    .path("id").asText();
            String path = "/sessions/" + session + "/takeaway-checkout";
            var menu = dish();
            db.sql("UPDATE catalog_item SET price=210.25 WHERE id=:id").param("id", menu).update();
            var draft = draft(session, menu);
            var allergyLine = draft(session, menu).withArray("lines").get(0).deepCopy();
            ((ObjectNode) allergyLine).withObject("/allergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
            draft.withArray("lines").add(allergyLine);
            var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
            var submission = submitBody(draft, quote).put("method", "MPESA").put("phoneNumber", "254700000000");
            var staged = json(send(terminal, "POST", path, submission, null), 200);
            String payment = staged.path("paymentId").asText();
            assertEquals("PENDING", staged.path("status").asText());
            assertEquals("MPESA", staged.path("method").asText());
            assertFalse(staged.hasNonNull("orderId"));
            assertFalse(staged.hasNonNull("pin"));
            json(send(terminal, "POST", path, submission, null), 200);
            org.mockito.Mockito.verify(gateway).initiate("fixture-access", UUID.fromString(payment), "254700000000", 42100);
            problem(send(HANDOFF_TOKEN, "POST", "/kitchen/cash-payments/" + payment,
                    object().put("expectedVersion", 1).put("receivedMinor", 21000), null), 409, "INVALID_TRANSITION");
            var callbackPath = "/payments/daraja/callback/" + payment;
            var callback = object();
            callback.putObject("Body").set("stkCallback", provider.deepCopy().put("ResultCode", 0).put("MpesaReceiptNumber", "FORGED00000"));
            assertEquals(204, send(null, "POST", callbackPath, callback, null).statusCode());
            assertEquals("PENDING", get(terminal, path, 200).path("status").asText());
            db.sql("UPDATE daraja_stk_payment SET last_query_at=NULL WHERE payment_id=CAST(:id AS uuid)")
                    .param("id", payment).update();
            var first = client.sendAsync(http(null, "POST", callbackPath, callback, null), HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(http(null, "POST", callbackPath, callback, null), HttpResponse.BodyHandlers.ofString());
            assertEquals(204, first.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(204, second.get(10, TimeUnit.SECONDS).statusCode());
            var confirmed = get(terminal, path, 200);
            assertEquals("SUCCEEDED", confirmed.path("status").asText());
            assertTrue(confirmed.hasNonNull("pin"));
            assertTrue(confirmed.hasNonNull("receiptProof"));
            var receipt = get(terminal, "/sessions/" + session + "/receipts/" + confirmed.path("receiptId").asText(), 200);
            assertEquals("MPESA", receipt.path("method").asText());
            assertEquals("SBXTAKE0123", receipt.path("mpesaReceiptNumber").asText());
            assertEquals(42050, receipt.path("amountMinor").asLong());
            assertEquals(42100, receipt.path("chargedMinor").asLong());
            assertEquals(50, receipt.path("roundingAdjustmentMinor").asLong());
            assertFalse(receipt.has("pin"));
            String order = confirmed.path("orderId").asText();
            var item = get(terminal, "/orders/" + order, 200).at("/lines/1/id").asText();
            json(review(CHEF_TOKEN, item, "DECLINE", 1), 200);
            var refundPath = "/kitchen/takeaway-refunds/" + item;
            var payout = object().put("reason", "Allergy rejection: cash handed to guest").put("cashHandedOver", true);
            assertEquals(21025, get(terminal, path, 200).path("refundDueMinor").asLong());
            assertEquals(403, send(CHEF_TOKEN, "POST", refundPath, payout, null).statusCode());
            problem(send(HANDOFF_TOKEN, "POST", refundPath, object(), null), 400, "BAD_REQUEST");
            problem(send(HANDOFF_TOKEN, "POST", refundPath, payout.deepCopy().put("cashHandedOver", false), null),
                    400, "BAD_REQUEST");
            db.sql("UPDATE takeaway_refund SET amount_minor=42051 WHERE item_id=CAST(:id AS uuid)").param("id", item).update();
            problem(send(HANDOFF_TOKEN, "POST", refundPath, payout, null), 409, "REFUND_LIMIT_EXCEEDED");
            db.sql("UPDATE takeaway_refund SET amount_minor=21025 WHERE item_id=CAST(:id AS uuid)").param("id", item).update();
            var payoutOne = client.sendAsync(http(HANDOFF_TOKEN, "POST", refundPath, payout, null), HttpResponse.BodyHandlers.ofString());
            var payoutTwo = client.sendAsync(http(HANDOFF_TOKEN, "POST", refundPath, payout, null), HttpResponse.BodyHandlers.ofString());
            assertEquals(java.util.List.of(200, 409), java.util.stream.Stream.of(payoutOne.join(), payoutTwo.join())
                    .map(HttpResponse::statusCode).sorted().toList());
            problem(send(HANDOFF_TOKEN, "POST", refundPath, payout, null), 409, "REFUND_ALREADY_RETURNED");
            assertEquals(0, get(terminal, path, 200).path("refundDueMinor").asLong());
            assertEquals(receipt, get(terminal, "/sessions/" + session + "/receipts/" + confirmed.path("receiptId").asText(), 200));
            try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
                managerLogin(manager);
                var detail = json(manager.send(request("/admin/orders/" + order, null).GET().build(),
                        HttpResponse.BodyHandlers.ofString()), 200);
                var refund = detail.path("payments").valueStream().filter(entry -> "REFUND".equals(entry.path("kind").asText()))
                        .findFirst().orElseThrow();
                assertEquals(item, refund.path("id").asText());
                assertEquals(payment, refund.path("reference").asText());
                assertEquals("CASH", refund.path("method").asText());
                assertEquals("WAITER", refund.at("/cash/role").asText());
                assertEquals(payout.path("reason").asText(), refund.path("refundReason").asText());
                var report = json(manager.send(request("/admin/orders?q=" + order + "&paymentMethod=MPESA", null)
                        .GET().build(), HttpResponse.BodyHandlers.ofString()), 200).path("summary");
                assertEquals(42100, report.path("confirmedSalesMinor").asLong());
                assertEquals(21025, report.path("cashRefundsMinor").asLong());
                assertEquals(21075, report.path("netRevenueMinor").asLong());
            }
            assertEquals(1, db.sql("SELECT count(*) FROM accepted_order WHERE session_id=CAST(:id AS uuid)")
                    .param("id", session).query(Integer.class).single());
            assertEquals(1, db.sql("SELECT count(*) FROM payment_receipt WHERE payment_id=CAST(:id AS uuid)")
                    .param("id", payment).query(Integer.class).single());
        } finally {
            org.mockito.Mockito.reset(gateway);
        }
    }

    @Test
    void darajaTakeawayTimeoutAfterCancellationFailsWithoutAdmissionOrSecondPush() throws Exception {
        var gateway = server.getBean(DarajaGateway.class);
        try {
            org.mockito.Mockito.when(gateway.enabled()).thenReturn(true);
            org.mockito.Mockito.when(gateway.accessToken()).thenReturn("fixture-access");
            var provider = object().put("CheckoutRequestID", "ws_fixture_timeout").put("MerchantRequestID", "fixture-timeout");
            org.mockito.Mockito.when(gateway.initiate(org.mockito.ArgumentMatchers.eq("fixture-access"),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("254700000000"),
                    org.mockito.ArgumentMatchers.anyLong())).thenReturn(provider.deepCopy().put("ResponseCode", "0"));
            org.mockito.Mockito.when(gateway.query("ws_fixture_timeout"))
                    .thenReturn(provider.deepCopy().put("ResultCode", 1037));
            String terminal = terminal(true);
            String session = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201)
                    .path("id").asText();
            String path = "/sessions/" + session;
            var draft = draft(session, dish());
            var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
            var submission = submitBody(draft, quote).put("method", "MPESA").put("phoneNumber", "254700000000");
            var staged = json(send(terminal, "POST", path + "/takeaway-checkout", submission, null), 200);
            String paymentId = staged.path("paymentId").asText();
            String payment = path + "/payments/" + paymentId;
            var cancelled = json(send(terminal, "POST", payment + "/cancel",
                    object().put("expectedVersion", get(terminal, payment, 200).path("version").asLong()), null), 200);
            assertEquals("PENDING", cancelled.path("status").asText());
            assertTrue(cancelled.path("cancellationRequested").asBoolean());
            for (int repeat = 0; repeat < 2; repeat++) {
                var result = json(send(terminal, "POST", payment + "/reconcile", null, null), 200);
                assertEquals("FAILED", result.path("status").asText());
                assertFalse(result.hasNonNull("receiptId"));
            }
            var finalCheckout = get(terminal, path + "/takeaway-checkout", 200);
            assertEquals("FAILED", finalCheckout.path("status").asText());
            assertFalse(finalCheckout.hasNonNull("orderId"));
            assertFalse(finalCheckout.hasNonNull("pin"));
            org.mockito.Mockito.verify(gateway).query("ws_fixture_timeout");
            org.mockito.Mockito.verify(gateway).initiate(org.mockito.ArgumentMatchers.eq("fixture-access"),
                    org.mockito.ArgumentMatchers.eq(UUID.fromString(paymentId)),
                    org.mockito.ArgumentMatchers.eq("254700000000"), org.mockito.ArgumentMatchers.anyLong());
        } finally {
            org.mockito.Mockito.reset(gateway);
        }
    }


    @Test
    void darajaDineInReconcilesAndManagerCountsMultiOrderVisitOnce() throws Exception {
        var gateway = server.getBean(DarajaGateway.class);
        try {
            org.mockito.Mockito.when(gateway.enabled()).thenReturn(true);
            org.mockito.Mockito.when(gateway.accessToken()).thenReturn("fixture-access");
            var provider = object().put("CheckoutRequestID", "ws_fixture_cancel").put("MerchantRequestID", "fixture-cancel");
            var settledProvider = object().put("CheckoutRequestID", "ws_fixture_dine").put("MerchantRequestID", "fixture-dine");
            org.mockito.Mockito.when(gateway.initiate(org.mockito.ArgumentMatchers.eq("fixture-access"),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq("254700000000"),
                    org.mockito.ArgumentMatchers.eq(42100L))).thenReturn(provider.deepCopy().put("ResponseCode", "0"),
                            settledProvider.deepCopy().put("ResponseCode", "0"));
            org.mockito.Mockito.when(gateway.query("ws_fixture_cancel")).thenReturn(provider.deepCopy().put("ResultCode", 1032));
            org.mockito.Mockito.when(gateway.query("ws_fixture_dine")).thenReturn(
                    settledProvider.deepCopy().put("ResultCode", 0).put("MpesaReceiptNumber", "SBXDINE0123"));
            String terminal = terminal(true);
            String session = session(terminal, "DINE_IN", 201);
            String path = "/sessions/" + session;
            var menu = dish();
            db.sql("UPDATE catalog_item SET price=210.25 WHERE id=:id").param("id", menu).update();
            String order = submitNew(terminal, session, menu);
            String secondOrder = submitNew(terminal, session, menu);
            var req = object().put("method", "MPESA").put("phoneNumber", "254700000000")
                    .put("expectedBillVersion", get(terminal, path + "/payable-balance", 200).path("billVersion").asLong());
            var key = UUID.randomUUID();
            problem(send(terminal, "POST", path + "/payments", req, key), 409, "HANDOFF_REQUIRED");
            String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
            patch(item, "PREPARING", 1, 200);
            patch(item, "READY", 2, 200);
            json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
            String secondItem = get(terminal, "/orders/" + secondOrder, 200).at("/lines/0/id").asText();
            patch(secondItem, "PREPARING", 1, 200);
            patch(secondItem, "READY", 2, 200);
            json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + secondOrder + "/handoff", transition("SERVED", 3), null), 200);
            var started = json(send(terminal, "POST", path + "/payments", req, key), 201);
            String payment = path + "/payments/" + started.path("id").asText();
            assertEquals("PENDING", started.path("status").asText());
            problem(send(terminal, "POST", path + "/payments", req.deepCopy().put("phoneNumber", "254700000001"), key),
                    409, "IDEMPOTENCY_CONFLICT");
            assertEquals("CANCELLED", json(send(terminal, "POST", payment + "/reconcile", null, null), 200).path("status").asText());
            assertTrue(get(terminal, path + "/payable-balance", 200).path("outstandingMinor").asLong() > 0);
            var one = client.sendAsync(http(terminal, "POST", path + "/payments", req, UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            var two = client.sendAsync(http(terminal, "POST", path + "/payments", req, UUID.randomUUID()), HttpResponse.BodyHandlers.ofString());
            var replies = java.util.List.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS));
            assertEquals(1, replies.stream().filter(reply -> reply.statusCode() == 201).count());
            assertEquals(1, replies.stream().filter(reply -> reply.statusCode() == 409).count());
            var pending = json(replies.stream().filter(reply -> reply.statusCode() == 201).findFirst().orElseThrow(), 201);
            String id = pending.path("id").asText();
            try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
                managerLogin(manager);
                String list = "/admin/orders?paymentMethod=MPESA&serviceType=DINE_IN";
                var before = json(manager.send(request(list + "&paymentStatus=PENDING", null).GET().build(),
                        HttpResponse.BodyHandlers.ofString()), 200);
                assertEquals(0, before.at("/summary/confirmedSalesMinor").asLong());
                var settled = json(send(terminal, "POST", path + "/payments/" + id + "/reconcile", null, null), 200);
                assertEquals("SUCCEEDED", settled.path("status").asText());
                assertEquals("SBXDINE0123", settled.path("mpesaReceiptNumber").asText());
                assertEquals(42050, settled.path("amountMinor").asLong());
                assertEquals(42100, settled.path("chargedMinor").asLong());
                assertEquals(50, settled.path("roundingAdjustmentMinor").asLong());
                assertEquals(42100, DarajaGateway.chargedMinor(42100));
                var history = json(manager.send(request("/admin/orders/" + order, null).GET().build(),
                        HttpResponse.BodyHandlers.ofString()), 200);
                var recorded = history.path("payments").valueStream().filter(entry -> id.equals(entry.path("id").asText()))
                        .findFirst().orElseThrow();
                assertEquals("MPESA", recorded.path("method").asText());
                assertEquals("SBXDINE0123", recorded.path("reference").asText());
                assertEquals(settled.path("receiptId").asText(), recorded.at("/receipt/number").asText());
                assertFalse(recorded.toString().contains("pin"));
                var after = json(manager.send(request(list + "&paymentStatus=SUCCESSFUL", null).GET().build(),
                        HttpResponse.BodyHandlers.ofString()), 200);
                assertEquals(2, after.at("/summary/totalOrders").asLong());
                assertEquals(42100, after.at("/summary/confirmedSalesMinor").asLong());
                var cash = json(manager.send(request("/admin/orders?q=" + order + "&paymentMethod=CASH", null).GET().build(),
                        HttpResponse.BodyHandlers.ofString()), 200);
                assertEquals(0, cash.at("/summary/confirmedSalesMinor").asLong());
            }
            var finished = get(terminal, path + "/payable-balance", 200);
            assertTrue(finished.path("readyToFinish").asBoolean());
            json(send(terminal, "POST", path + "/close", object()
                    .put("expectedBillVersion", finished.path("billVersion").asLong()), null), 200);
        } finally {
            org.mockito.Mockito.reset(gateway);
        }
    }

    @Test
    void publicTakeawayDisplayExcludesUnrelatedOrdersAndProtectsPrivateEndpoints() throws Exception {
        // This suite shares a restaurant; existing paid takeaways can still be active.
        var baseline = get(null, "/takeaway-display", 200);
        String terminal = terminal(true);
        String dineIn = session(terminal, "DINE_IN", 201);
        String dineOrder = submitNew(terminal, dineIn, dish());
        String legacyTerminal = terminal(false);
        String legacyVisit = session(legacyTerminal, "TAKEAWAY", 201);
        submitNew(legacyTerminal, legacyVisit, dish());
        var reply = send(null, "GET", "/takeaway-display", null, null);
        var display = json(reply, 200);
        assertEquals(baseline, display, "Dine-in and legacy takeaway must not change the public feed");
        assertEquals(3, display.size());
        assertEquals("no-store", reply.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(403, send(terminal, "POST", "/takeaway-display", object(), null).statusCode());
        assertEquals(401, send(null, "GET", "/orders/" + dineOrder, null, null).statusCode());
        assertEquals(401, send(null, "GET", "/kitchen/orders", null, null).statusCode());
        assertEquals(401, send(null, "GET", "/sessions/" + legacyVisit + "/takeaway-checkout", null, null).statusCode());
    }

    @Test
    void paymentFirstTakeawayCapturesOnceRecoversAndRequiresPrivatePickupProof() throws Exception {
        String terminal = terminal(true);
        var visit = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201);
        String session = visit.path("id").asText();
        String path = "/sessions/" + session + "/takeaway-checkout";
        var draft = draft(session, dish());
        var held = draft(session, dish()).at("/lines/0").deepCopy();
        ((ObjectNode) held).withObject("/allergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        draft.withArray("lines").add(held);
        UUID unavailableDish = dish();
        db.sql("""
                INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds)
                SELECT :menu,id,60 FROM kitchen_station WHERE code='HOT'
                """).param("menu", unavailableDish).update();
        draft.withArray("lines").add(draft(session, unavailableDish).at("/lines/0"));
        draft.withArray("lines").add(draft(session, dish()).at("/lines/0"));
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        var submission = submitBody(draft, quote);
        problem(send(terminal, "POST", "/orders", submission, UUID.randomUUID()), 409, "TAKEAWAY_PAYMENT_REQUIRED");
        var checkout = json(send(terminal, "POST", path, submission, null), 200);
        assertEquals(checkout, json(send(terminal, "POST", path, submission, null), 200));
        assertFalse(checkout.has("pin"));
        assertFalse(checkout.hasNonNull("orderId"));
        String publicReference = checkout.path("pickupReference").asText();
        assertPickupDisplay(publicReference, "");
        assertEquals(401, send(null, "GET", path, null, null).statusCode());
        assertEquals(0, db.sql("SELECT count(*) FROM accepted_order WHERE session_id=CAST(:id AS uuid)")
                .param("id", session).query(Integer.class).single());
        String payment = checkout.path("paymentId").asText();
        String cash = "/kitchen/cash-payments/" + payment;
        var tender = object().put("expectedVersion", 1).put("receivedMinor", checkout.path("amountMinor").asLong());
        assertEquals(403, send(STAFF_TOKEN, "POST", cash, tender, null).statusCode());
        db.sql("""
                CREATE FUNCTION rr_fail_takeaway_admission() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'interrupted fixture'; END; $$;
                CREATE TRIGGER rr_fail_takeaway_admission BEFORE INSERT ON accepted_order
                FOR EACH ROW EXECUTE FUNCTION rr_fail_takeaway_admission()
                """).update();
        try {
            var captured = json(send(HANDOFF_TOKEN, "POST", cash, tender, null), 200);
            assertTrue(captured.path("checkoutRecoveryRequired").asBoolean());
            assertTrue(get(terminal, path, 200).path("cashCaptured").asBoolean());
            assertFalse(get(terminal, path, 200).hasNonNull("orderId"));
            assertPickupDisplay(publicReference, "");
        } finally {
            db.sql("DROP TRIGGER rr_fail_takeaway_admission ON accepted_order").update();
            db.sql("DROP FUNCTION rr_fail_takeaway_admission()").update();
        }
        restartServer();
        assertTrue(get(terminal, path, 200).path("cashCaptured").asBoolean());
        assertEquals("SUCCEEDED", json(send(HANDOFF_TOKEN, "POST", cash, tender, null), 200).path("status").asText());
        assertEquals("SUCCEEDED", json(send(HANDOFF_TOKEN, "POST", cash, tender, null), 200).path("status").asText());
        var paid = get(terminal, path, 200);
        assertPickupDisplay(publicReference, "submitted");
        String order = paid.path("orderId").asText();
        assertTrue(paid.path("pin").asText().matches("[0-9]{6}"));
        assertTrue(paid.path("receiptProof").asText().length() > 20);
        assertFalse(ticket(order).toString().contains("receiptProof"));
        String receiptPath = "/sessions/" + session + "/receipts/" + paid.path("receiptId").asText();
        var receipt = get(terminal, receiptPath, 200);
        var original = get(terminal, "/orders/" + order, 200);
        String rejected = original.at("/lines/1/id").asText();
        json(review(CHEF_TOKEN, rejected, "DECLINE", 1), 200);
        String unavailable = original.at("/lines/2/id").asText();
        db.sql("""
                INSERT INTO kitchen_station_chef(station_id,chef_id)
                SELECT id,:chef FROM kitchen_station WHERE code='HOT' ON CONFLICT DO NOTHING
                """).param("chef", PREP_CHEF).update();
        db.sql("UPDATE staff_account SET available_until=now()+interval '10 minutes' WHERE id=:chef")
                .param("chef", PREP_CHEF).update();
        var rejection = object().put("expectedVersion", 1).put("reason", "Fixture dish unavailable");
        json(send(PREP_TOKEN, "POST", "/kitchen/items/" + unavailable + "/takeaway-unavailable", rejection, null), 200);
        String unavailableRefund = "/kitchen/takeaway-refunds/" + unavailable;
        json(send(HANDOFF_TOKEN, "POST", unavailableRefund, object(), null), 200);
        assertEquals(receipt, get(terminal, receiptPath, 200));
        String refund = "/kitchen/takeaway-refunds/" + rejected;
        assertEquals(403, send(STAFF_TOKEN, "POST", refund, object(), null).statusCode());
        var returned = json(send(HANDOFF_TOKEN, "POST", refund, object(), null), 200);
        assertEquals(original.at("/lines/1/pricing/extendedMinor").asLong(), returned.path("amountMinor").asLong());
        problem(send(HANDOFF_TOKEN, "POST", refund, object(), null), 409, "REFUND_ALREADY_RETURNED");

        json(send(terminal, "POST", path + "/release", object(), null), 200);
        json(send(terminal, "POST", path + "/release", object(), null), 200);
        String next = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201).path("id").asText();
        assertNotEquals(session, next);
        problem(send(terminal, "GET", path, null, null), 404, "NOT_FOUND");
        String item = original.at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        assertPickupDisplay(publicReference, "preparing");
        patch(item, "READY", 2, 200);
        assertPickupDisplay(publicReference, "preparing");
        String secondItem = original.at("/lines/3/id").asText();
        patch(secondItem, "PREPARING", 1, 200);
        patch(secondItem, "READY", 2, 200);
        assertPickupDisplay(publicReference, "ready");
        int version = ticket(order).at("/order/version").asInt();
        String handoff = "/kitchen/orders/" + order + "/handoff";
        var pickup = transition("COLLECTED", version);
        problem(send(HANDOFF_TOKEN, "POST", handoff, pickup, null), 409, "PICKUP_PROOF_REQUIRED");
        problem(send(HANDOFF_TOKEN, "POST", handoff, pickup.deepCopy().put("pickupProof", "not-a-proof"), null),
                422, "PICKUP_PROOF_INVALID");
        problem(send(HANDOFF_TOKEN, "POST", handoff, pickup.deepCopy().put("pickupProof", paid.path("pin").asText()), null),
                429, "PICKUP_RETRY_LATER");
        db.sql("UPDATE takeaway_checkout SET collection_retry_after=now()-interval '1 second' WHERE session_id=CAST(:id AS uuid)")
                .param("id", session).update();
        var collected = json(send(HANDOFF_TOKEN, "POST", handoff,
                pickup.deepCopy().put("pickupProof", paid.path("receiptProof").asText()), null), 200);
        assertEquals("COLLECTED", collected.at("/order/status").asText());
        assertPickupDisplay(publicReference, "");
        assertEquals("RECEIPT_PROOF", db.sql("SELECT collection_evidence FROM takeaway_checkout WHERE session_id=CAST(:id AS uuid)")
                .param("id", session).query(String.class).single());
        problem(send(HANDOFF_TOKEN, "POST", handoff, pickup.deepCopy().put("pickupProof", paid.path("pin").asText()), null),
                409, "VERSION_CONFLICT");

        var nextDraft = draft(next, dish());
        var nextQuote = json(send(terminal, "POST", "/order-quotes", nextDraft, null), 200);
        String nextPath = "/sessions/" + next + "/takeaway-checkout";
        var nextCheckout = json(send(terminal, "POST", nextPath, submitBody(nextDraft, nextQuote), null), 200);
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/cash-payments/" + nextCheckout.path("paymentId").asText(),
                object().put("expectedVersion", 1).put("receivedMinor", nextCheckout.path("amountMinor").asLong()), null), 200);
        var nextPaid = get(terminal, nextPath, 200);
        String nextOrder = nextPaid.path("orderId").asText();
        String nextItem = get(terminal, "/orders/" + nextOrder, 200).at("/lines/0/id").asText();
        String nextHandoff = "/kitchen/orders/" + nextOrder + "/handoff";
        var nextPin = transition("COLLECTED", 1).put("pickupProof", nextPaid.path("pin").asText());
        problem(send(HANDOFF_TOKEN, "POST", nextHandoff, nextPin, null), 409, "INVALID_TRANSITION");
        patch(nextItem, "PREPARING", 1, 200);
        patch(nextItem, "READY", 2, 200);
        nextPin.put("expectedVersion", ticket(nextOrder).at("/order/version").asInt());
        assertEquals("COLLECTED", json(send(HANDOFF_TOKEN, "POST", nextHandoff, nextPin, null), 200).at("/order/status").asText());
        json(send(terminal, "POST", nextPath + "/release", object(), null), 200);
        assertNotEquals(next, json(send(terminal, "POST", "/sessions",
                object().put("mode", "TAKEAWAY").put("intent", "RESUME_COMPLETION"), null), 201).path("id").asText());
    }

    private static void assertPickupDisplay(String reference, String section) throws Exception {
        var publicView = get(null, "/takeaway-display", 200);
        assertEquals(3, publicView.size());
        assertEquals(section.equals("submitted"), publicView.path("submitted").valueStream()
                .anyMatch(value -> reference.equals(value.asText())));
        assertEquals(section.equals("preparing"), publicView.path("preparing").valueStream()
                .anyMatch(value -> reference.equals(value.asText())));
        assertEquals(section.equals("ready"), publicView.path("ready").valueStream()
                .anyMatch(value -> reference.equals(value.asText())));
    }

    @Test
    void dineInPackagingSurvivesQuoteReplayKitchenAndTableHandoff() throws Exception {
        String customer = terminal(true);
        String visit = session(customer, "DINE_IN", 201);
        UUID menu = dish();
        var draft = draft(visit, menu);
        var first = (ObjectNode) draft.at("/lines/0");
        first.put("quantity", 2).put("packagedQuantity", 1);
        draft.withArray("lines").add(first.deepCopy().put("clientLineId", UUID.randomUUID().toString())
                .put("quantity", 3).put("packagedQuantity", 3).put("preparationInstructions", "Different configuration"));
        var invalid = draft.deepCopy();
        ((ObjectNode) invalid.at("/lines/0")).put("packagedQuantity", 3);
        assertEquals(400, send(customer, "POST", "/order-quotes", invalid, null).statusCode());
        String pickupCustomer = terminal(true);
        String pickupVisit = session(pickupCustomer, "TAKEAWAY", 201);
        var pickupDraft = draft.deepCopy().put("sessionId", pickupVisit);
        problem(send(pickupCustomer, "POST", "/order-quotes", pickupDraft, null), 422, "INVALID_SELECTION");

        var quote = json(send(customer, "POST", "/order-quotes", draft, null), 200);
        assertEquals(1, quote.at("/lines/0/packagedQuantity").asInt());
        assertEquals(3, quote.at("/lines/1/packagedQuantity").asInt());
        var platedOnly = draft.deepCopy();
        platedOnly.withArray("lines").forEach(line -> ((ObjectNode) line).remove("packagedQuantity"));
        var regular = json(send(customer, "POST", "/order-quotes", platedOnly, null), 200);
        assertEquals(regular.path("totals"), quote.path("totals"));
        var submission = submitBody(draft, quote);
        UUID key = UUID.randomUUID();
        var stale = submitBody(platedOnly, quote);
        problem(send(customer, "POST", "/orders", stale, key), 422, "INVALID_SELECTION");
        var accepted = json(send(customer, "POST", "/orders", submission, key), 201);
        assertEquals(accepted, json(send(customer, "POST", "/orders", submission, key), 200));

        String id = accepted.path("id").asText();
        var kitchen = ticket(id);
        assertEquals("DINE_IN", kitchen.at("/order/mode").asText());
        assertEquals(1, kitchen.at("/order/lines/0/pricing/packagedQuantity").asInt());
        var waiter = get(HANDOFF_TOKEN, "/kitchen/orders", 200).path("tickets").valueStream()
                .filter(row -> id.equals(row.at("/order/id").asText())).findFirst().orElseThrow();
        assertEquals(3, waiter.at("/order/lines/1/pricing/packagedQuantity").asInt());
        assertEquals("Table 07", waiter.path("serviceDestination").asText());
        for (var line : accepted.path("lines")) {
            String item = line.path("id").asText();
            patch(item, "PREPARING", 1, 200);
            patch(item, "READY", 2, 200);
        }
        var ready = get(customer, "/orders/" + id, 200);
        int version = ready.path("version").asInt();
        String handoff = "/kitchen/orders/" + id + "/handoff";
        problem(send(HANDOFF_TOKEN, "POST", handoff, transition("COLLECTED", version), null), 409, "INVALID_TRANSITION");
        json(send(HANDOFF_TOKEN, "POST", handoff, transition("SERVED", version), null), 200);
        var served = get(customer, "/orders/" + id, 200);
        assertEquals("SERVED", served.path("status").asText());
        assertEquals(1, served.at("/lines/0/pricing/packagedQuantity").asInt());
        assertEquals(3, served.at("/lines/1/pricing/packagedQuantity").asInt());
        assertEquals(quote.at("/totals/totalMinor"), get(customer, "/sessions/" + visit + "/bill", 200).at("/totals/totalMinor"));
    }

    @Test
    void customerResetClosesEmptyVisitAndReplaysWithoutLosingTableAssignment() throws Exception {
        String terminal = terminal(true);
        String first = session(terminal, "DINE_IN", 201);
        String path = "/sessions/" + first;
        var device = get(terminal, "/device", 200).path("table");
        var reset = object().put("intent", "START_NEW_CUSTOMER").put("expectedBillVersion", 1);
        problem(send(terminal(true), "POST", path + "/close", reset, null), 404, "NOT_FOUND");
        assertEquals(first, session(terminal, "DINE_IN", 200));
        assertEquals("CLOSED", json(send(terminal, "POST", path + "/close", reset, null), 200).path("status").asText());
        assertEquals("CLOSED", json(send(terminal, "POST", path + "/close", reset, null), 200).path("status").asText());
        assertNotEquals(first, session(terminal, "DINE_IN", 201));
        assertEquals(device, get(terminal, "/device", 200).path("table"));
    }

    @Test
    void customerResetCancelsUnstartedItemsAndKeepsTheOrder() throws Exception {
        String terminal = terminal(true);
        String visit = session(terminal, "TAKEAWAY", 201);
        String order = submitNew(terminal, visit, dish());
        String path = "/sessions/" + visit;
        var reset = object().put("intent", "START_NEW_CUSTOMER").put("expectedBillVersion", 2);
        assertEquals("CLOSED", json(send(terminal, "POST", path + "/close", reset, null), 200).path("status").asText());
        assertEquals("CANCELLED", get(terminal, "/orders/" + order, 200).path("status").asText());
        assertNotEquals(visit, session(terminal, "TAKEAWAY", 201));
    }

    @Test
    void customerResetPreservesVisitWhenPreparationHasStarted() throws Exception {
        String terminal = terminal(true);
        String visit = session(terminal, "DINE_IN", 201);
        String order = submitNew(terminal, visit, dish());
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        String path = "/sessions/" + visit;
        var reset = object().put("intent", "START_NEW_CUSTOMER")
                .put("expectedBillVersion", get(terminal, path + "/payable-balance", 200).path("billVersion").asLong());
        problem(send(terminal, "POST", path + "/close", reset, null), 409, "RESET_PREPARING");
        assertEquals(visit, session(terminal, "DINE_IN", 200));
        assertEquals("PREPARING", get(terminal, "/orders/" + order, 200).path("status").asText());
    }

    @Test
    void unpaidTakeawayCancellationAndCashConfirmationCannotBothSucceed() throws Exception {
        String terminal = terminal(true);
        String visit = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201)
                .path("id").asText();
        String path = "/sessions/" + visit;
        var draft = draft(visit, dish());
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        var staged = json(send(terminal, "POST", path + "/takeaway-checkout", submitBody(draft, quote), null), 200);
        String payment = staged.path("paymentId").asText();
        String cancel = path + "/payments/" + payment + "/cancel";
        var version = object().put("expectedVersion", staged.path("version").asLong());
        var tender = version.deepCopy().put("receivedMinor", staged.path("amountMinor").asLong());
        var customer = client.sendAsync(http(terminal, "POST", cancel, version, null), HttpResponse.BodyHandlers.ofString());
        var staff = client.sendAsync(http(HANDOFF_TOKEN, "POST", "/kitchen/cash-payments/" + payment, tender, null),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(1, java.util.stream.Stream.of(customer.join(), staff.join())
                .filter(response -> response.statusCode() == 200).count());
        var checkout = get(terminal, path + "/takeaway-checkout", 200);
        if (customer.join().statusCode() == 200) {
            assertEquals("CANCELLED", checkout.path("status").asText());
            assertFalse(checkout.hasNonNull("orderId"));
            assertFalse(checkout.hasNonNull("receiptId"));
            assertFalse(checkout.path("cashCaptured").asBoolean());
            assertPickupDisplay(checkout.path("pickupReference").asText(), "");
            assertEquals("CANCELLED", json(send(terminal, "POST", cancel, version, null), 200).path("status").asText());
        } else {
            assertEquals(409, customer.join().statusCode());
            assertEquals("SUCCEEDED", checkout.path("status").asText());
            assertTrue(checkout.hasNonNull("receiptId"));
        }
    }

    @Test
    void startNewCustomerCancelsUnpaidTakeawayCheckout() throws Exception {
        String terminal = terminal(true);
        String visit = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201)
                .path("id").asText();
        String path = "/sessions/" + visit;
        var draft = draft(visit, dish());
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        json(send(terminal, "POST", path + "/takeaway-checkout", submitBody(draft, quote), null), 200);
        var reset = object().put("intent", "START_NEW_CUSTOMER")
                .put("expectedBillVersion", get(terminal, path + "/payable-balance", 200).path("billVersion").asLong());
        assertEquals("CLOSED", json(send(terminal, "POST", path + "/close", reset, null), 200).path("status").asText());
        assertEquals("CANCELLED", get(terminal, path + "/takeaway-checkout", 200).path("status").asText());
        var next = json(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null), 201);
        assertNotEquals(visit, next.path("id").asText());
    }

    @Test
    void acceptedItemChangesRepriceReleaseAndPreserveOtherLinesAndSubmission() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "TAKEAWAY", 201);
        UUID firstDish = dish();
        UUID replacement = dish();
        UUID station = db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
        db.sql("""
                INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds,upper_duration_seconds)
                VALUES (:first,:station,60,90),(:replacement,:station,75,100)
                """).param("first",firstDish).param("replacement",replacement).param("station",station).update();
        var draft = draft(session,firstDish);
        draft.withArray("lines").add(draft(session,firstDish).at("/lines/0"));
        var quote = json(send(terminal,"POST","/order-quotes",draft,null),200);
        var submission = submitBody(draft,quote);
        UUID submitKey = UUID.randomUUID();
        db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES(:station,:chef) ON CONFLICT DO NOTHING")
                .param("station",station).param("chef",PREP_CHEF).update();
        db.sql("UPDATE staff_account SET available_until=now()+interval '1 hour' WHERE id=:chef")
                .param("chef",PREP_CHEF).update();
        var original = json(send(terminal,"POST","/orders",submission,submitKey),201);
        String order = original.path("id").asText();
        String item = original.at("/lines/0/id").asText();
        assertTrue(original.at("/lines/0/customerChangeAllowed").asBoolean());
        assertTrue(original.at("/lines/0/customerChangeBlockedReason").isNull());
        json(send(PREP_TOKEN,"POST","/kitchen/items/"+item+"/ownership",
                object().put("action","CLAIMED").put("expectedVersion",1),null),200);
        String path = "/sessions/"+session+"/orders/"+order+"/items/"+item;
        var input = object().put("expectedOrderVersion",2).put("expectedItemVersion",2);
        var line = input.putObject("replacement").put("menuItemId",replacement.toString()).put("quantity",2)
                .put("preparationInstructions","Less hot");
        String group = legacyId(replacement + "/group/", "sweetener");
        line.putArray("selections").addObject().put("groupId",group)
                .putArray("optionIds").add(legacyId(group + "/option/", "honey"));
        problem(send(terminal(true),"POST",path+"/preview",input,null),404,"NOT_FOUND");
        db.sql("""
                INSERT INTO kitchen_option_workload(menu_item_id,group_id,option_id,lower_seconds,upper_seconds)
                VALUES (:menu,:group,:option,10,20)
                """).param("menu",replacement).param("group",UUID.fromString(group))
                .param("option",UUID.fromString(legacyId(group + "/option/", "honey"))).update();
        var preview = json(send(terminal,"POST",path+"/preview",input,null),200);
        assertEquals(44050,preview.at("/pricing/extendedMinor").asLong());
        var edit = input.deepCopy().put("fingerprint", preview.path("fingerprint").asText());
        db.sql("UPDATE catalog_item SET price=211.25 WHERE id=:id").param("id",replacement).update();
        problem(send(terminal,"POST",path+"/edit",edit,UUID.randomUUID()),409,"PRICE_CHANGED");
        edit.put("fingerprint",json(send(terminal,"POST",path+"/preview",input,null),200).path("fingerprint").asText());
        UUID editKey=UUID.randomUUID();
        var outcome=json(send(terminal,"POST",path+"/edit",edit,editKey),200);
        assertEquals(outcome,json(send(terminal,"POST",path+"/edit",edit,editKey),200));
        problem(send(terminal,"POST",path+"/edit",edit.deepCopy().put("expectedItemVersion",1),editKey),409,"IDEMPOTENCY_CONFLICT");
        var changed=get(terminal,"/orders/"+order,200);
        assertEquals(replacement.toString(),changed.at("/lines/0/pricing/menuItemId").asText());
        assertEquals(2,changed.at("/lines/0/pricing/quantity").asInt());
        assertEquals(170L, db.sql("SELECT estimated_lower_seconds FROM accepted_order_item WHERE id=CAST(:id AS uuid)")
                .param("id", item).query(Long.class).single());
        assertEquals(original.at("/lines/1"),changed.at("/lines/1"));
        assertEquals(original,json(send(terminal,"POST","/orders",submission,submitKey),200));
        assertTrue(ticket(order).path("itemChefs").path(item).isMissingNode());
        assertEquals(3,outcome.path("billVersion").asLong());
        var bill = get(terminal,"/sessions/"+session+"/payable-balance",200);
        assertEquals(65275L,bill.path("outstandingMinor").asLong());
        var reviewedBeforePayment = input.deepCopy().put("expectedOrderVersion",3).put("expectedItemVersion",3);
        var beforePayment = json(send(terminal,"POST",path+"/preview",reviewedBeforePayment,null),200);
        reviewedBeforePayment.put("fingerprint",beforePayment.path("fingerprint").asText());
        var pending = json(send(terminal,"POST","/sessions/"+session+"/payments",
                object().put("expectedBillVersion",3).put("method","CASH"),UUID.randomUUID()),201);
        var cancel=object().put("expectedOrderVersion",3).put("expectedItemVersion",3);
        problem(send(terminal,"POST",path+"/cancel",cancel,UUID.randomUUID()),409,"PAYMENT_PENDING");
        assertEquals("PAYMENT_PENDING",get(terminal,"/orders/"+order,200).at("/lines/0/customerChangeBlockedReason").asText());
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf=manager.send(request("/admin/csrf",null).GET().build(),HttpResponse.BodyHandlers.ofString()).body();
            json(manager.send(managerPost("/admin/payments/"+pending.path("id").asText()+"/resolve-cash",csrf,
                    object().put("expectedVersion",1).put("status","FAILED").put("reason","No collection")),HttpResponse.BodyHandlers.ofString()),200);
        }
        problem(send(terminal,"POST",path+"/edit",reviewedBeforePayment,UUID.randomUUID()),409,"PRICE_CHANGED");
        UUID cancelKey=UUID.randomUUID();
        var cancelled=json(send(terminal,"POST",path+"/cancel",cancel,cancelKey),200);
        assertEquals(cancelled,json(send(terminal,"POST",path+"/cancel",cancel,cancelKey),200));
        assertEquals(21025,get(terminal,"/sessions/"+session+"/bill",200).at("/totals/totalMinor").asLong());
        String last=changed.at("/lines/1/id").asText();
        json(send(terminal,"POST","/sessions/"+session+"/orders/"+order+"/items/"+last+"/cancel",
                object().put("expectedOrderVersion",4).put("expectedItemVersion",1),UUID.randomUUID()),200);
        assertEquals("CANCELLED",get(terminal,"/orders/"+order,200).path("status").asText());
        assertFalse(get(STAFF_TOKEN,"/kitchen/orders",200).path("tickets").toString().contains(order));
        assertEquals(0,get(terminal,"/sessions/"+session+"/bill",200).at("/totals/totalMinor").asLong());
        assertEquals(3,db.sql("SELECT count(*) FROM accepted_item_change WHERE order_id=CAST(:id AS uuid)")
                .param("id",order).query(Integer.class).single());
    }

    @Test
    void chefStartAndCustomerCancellationSerializeOnTheOrder() throws Exception {
        String terminal=terminal(true);
        String session=session(terminal,"DINE_IN",201);
        UUID menu=dish();
        UUID station=db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
        db.sql("INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds) VALUES (:menu,:station,60)")
                .param("menu",menu).param("station",station).update();
        db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES(:station,:chef) ON CONFLICT DO NOTHING")
                .param("station",station).param("chef",PREP_CHEF).update();
        db.sql("UPDATE staff_account SET available_until=now()+interval '1 hour' WHERE id=:chef")
                .param("chef",PREP_CHEF).update();
        String order=submitNew(terminal,session,menu);
        String item=get(terminal,"/orders/"+order,200).at("/lines/0/id").asText();
        json(send(PREP_TOKEN,"POST","/kitchen/items/"+item+"/ownership",
                object().put("action","CLAIMED").put("expectedVersion",1),null),200);
        String path="/sessions/"+session+"/orders/"+order+"/items/"+item+"/cancel";
        var cancel=object().put("expectedItemVersion",2).put("expectedOrderVersion",2);
        var start=client.sendAsync(http(PREP_TOKEN,"PATCH",itemPath(item),transition("PREPARING",2),null),
                HttpResponse.BodyHandlers.ofString());
        var drop=client.sendAsync(http(terminal,"POST",path,cancel,UUID.randomUUID()),HttpResponse.BodyHandlers.ofString());
        var first=start.get(10,TimeUnit.SECONDS);
        var second=drop.get(10,TimeUnit.SECONDS);
        if (first.statusCode()==200) {
            problem(second,409,"ITEM_PREPARATION_STARTED");
            assertEquals("PREPARING",get(terminal,"/orders/"+order,200).path("status").asText());
            String visitPath = "/sessions/" + session;
            var reset = object().put("intent", "START_NEW_CUSTOMER")
                    .put("expectedBillVersion", get(terminal, visitPath + "/payable-balance", 200).path("billVersion").asLong());
            problem(send(terminal, "POST", visitPath + "/close", reset, null), 409, "RESET_PREPARING");
        } else {
            problem(first,409,"VERSION_CONFLICT");
            json(second,200);
            assertEquals("CANCELLED",get(terminal,"/orders/"+order,200).path("status").asText());
        }
    }

    @Test
    void acceptedItemEditRevalidatesAllergensAndSettlementFreezesReceivedItems() throws Exception {
        String customer=terminal(true);
        String session=session(customer,"DINE_IN",201);
        UUID safe=dish(), milk=dish();
        db.sql("UPDATE catalog_item SET allergens='[]',ingredients='[\"Tea\"]' WHERE id=:id").param("id",safe).update();
        var draft=draft(session,safe);
        draft.withObject("/visitAllergy").put("kind","DISCLOSED").putArray("allergens").add("MILK");
        var quote=json(send(customer,"POST","/order-quotes",draft,null),200);
        var order=json(send(customer,"POST","/orders",submitBody(draft,quote),UUID.randomUUID()),201);
        String prefix="/sessions/"+session+"/orders/"+order.path("id").asText()+"/items/"+order.at("/lines/0/id").asText();
        var input=object().put("expectedItemVersion",1).put("expectedOrderVersion",1);
        input.putObject("replacement").put("menuItemId",milk.toString()).put("quantity",1)
                .put("preparationInstructions","").putArray("selections");
        problem(send(customer,"POST",prefix+"/preview",input,null),422,"ALLERGEN_CONFLICT");

        String paying=terminal(true);
        String paidSession=session(paying,"TAKEAWAY",201);
        String paidOrder=submitNew(paying,paidSession,milk);
        String paidItem=get(paying,"/orders/"+paidOrder,200).at("/lines/0/id").asText();
        var attempt=json(send(paying,"POST","/sessions/"+paidSession+"/payments",
                object().put("method","CASH").put("expectedBillVersion",2),UUID.randomUUID()),201);
        try (var manager=HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf=manager.send(request("/admin/csrf",null).GET().build(),HttpResponse.BodyHandlers.ofString()).body();
            collectManagerCash(manager, csrf, attempt.path("id").asText());
            json(manager.send(managerPost("/admin/payments/"+attempt.path("id").asText()+"/review-cash",csrf,
                    object().put("expectedVersion",2).put("expectedBillVersion",2)),HttpResponse.BodyHandlers.ofString()),200);
        }
        String paidPath="/sessions/"+paidSession+"/orders/"+paidOrder+"/items/"+paidItem;
        problem(send(paying,"POST",paidPath+"/preview",input,null),409,"ALREADY_SETTLED");
        problem(send(paying,"POST",paidPath+"/cancel",object().put("expectedOrderVersion",1).put("expectedItemVersion",1),
                UUID.randomUUID()),409,"ALREADY_SETTLED");
        assertEquals("ALREADY_SETTLED",get(paying,"/orders/"+paidOrder,200).at("/lines/0/customerChangeBlockedReason").asText());
    }

    @Test
    void myOrdersExplainsPreparationAndExpiredVisits() throws Exception {
        String customer = terminal(true);
        String session = session(customer, "DINE_IN", 201);
        String first = submitNew(customer, session, dish());
        String second = submitNew(customer, session, dish());
        String item = get(customer, "/orders/" + first, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        assertEquals("PREPARATION_STARTED", get(customer, "/orders/" + first, 200)
                .at("/lines/0/customerChangeBlockedReason").asText());
        db.sql("UPDATE dining_session SET expires_at=created_at+interval '1 millisecond' WHERE id=CAST(:id AS uuid)")
                .param("id", session).update();
        var orders = get(customer, "/sessions/" + session + "/orders", 200).path("orders");
        var expired = orders.valueStream().filter(order -> second.equals(order.path("id").asText())).findFirst().orElseThrow();
        assertFalse(expired.at("/lines/0/customerChangeAllowed").asBoolean());
        assertEquals("VISIT_EXPIRED", expired.at("/lines/0/customerChangeBlockedReason").asText());
    }

    private static UUID dish() {
        UUID id = UUID.randomUUID();
        db.sql("""
                INSERT INTO catalog_item (id, category_id, name, description, cuisine, price, serving_size, ingredients,
                    allergens, dietary_tags, prep_minutes, kitchen_station, availability, archived,
                    customization_groups, display_order)
                VALUES (:id, (SELECT id FROM catalog_category WHERE name = 'Beverages'), 'Test tea', 'A fixture dish',
                    'INTERNATIONAL', 210.25, '250 ml', '["Tea","Milk"]', '["MILK"]', '[]', 10, 'Drinks',
                    'AVAILABLE', false, '[{"id":"sweetener","name":"Sweetener","selection":"EXTRA","minimum":0,
                    "maximum":1,"choices":[{"id":"honey","name":"Honey","priceAdjustment":10}]}]', 0)
                """).param("id", id).update();
        return id;
    }

    private static String terminal(boolean assigned) {
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO ordering_terminal (id, restaurant_id, table_id) VALUES (:id, :restaurant, :table)")
                .param("id", id).param("restaurant", RESTAURANT).param("table", assigned ? TABLE : null).update();
        String token = token();
        credential(token, id, "TERMINAL");
        return token;
    }

    private static void credential(String token, UUID terminal, String scope) {
        db.sql("""
                INSERT INTO ordering_credential (id, restaurant_id, terminal_id, scope, token_sha256, expires_at)
                VALUES (:id, :restaurant, :terminal, :scope, :hash, now() + interval '1 hour')
                """).param("id", UUID.randomUUID()).param("restaurant", RESTAURANT).param("terminal", terminal)
                .param("scope", scope).param("hash", digest(token)).update();
    }

    private static String createWaiter(String username) {
        String entryCredential = token();
        String sessionToken = "ks_" + token();
        UUID waiter = UUID.randomUUID();
        credential(entryCredential, null, "KITCHEN");
        db.sql("""
                INSERT INTO staff_account (id,username,staff_role,credential_id,available_until,
                    waiter_all_tables,waiter_takeaway)
                SELECT :id,:username,'WAITER',id,now()+interval '8 hours',true,true
                FROM ordering_credential WHERE token_sha256=:hash
                """).param("id", waiter).param("username", username).param("hash", digest(entryCredential)).update();
        db.sql("""
                INSERT INTO kitchen_staff_session (token_sha256,staff_id,entry_credential_id,expires_at)
                SELECT :session,:staff,id,now()+interval '10 minutes' FROM ordering_credential
                WHERE token_sha256=:entry
                """).param("session", digest(sessionToken)).param("staff", waiter)
                .param("entry", digest(entryCredential)).update();
        return sessionToken;
    }

    private static void sendDroppingResponse(String token, String path, JsonNode body) throws Exception {
        int port = server.getWebServer().getPort();
        byte[] content = body.toString().getBytes(StandardCharsets.UTF_8);
        try (var socket = (javax.net.ssl.SSLSocket) tls.trust().getSocketFactory()
                .createSocket("127.0.0.1", port)) {
            socket.startHandshake();
            String headers = "POST /api/v1" + path + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + content.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            var output = socket.getOutputStream();
            output.write(headers.getBytes(StandardCharsets.US_ASCII));
            output.write(content);
            output.flush();
            Thread.sleep(100);
        }
    }

    private static String token() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String legacyId(String namespace, String value) {
        return UUID.nameUUIDFromBytes((namespace + value).getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String session(String terminal, String mode, int status) throws Exception {
        String id = json(send(terminal, "POST", "/sessions", object().put("mode", mode), null), status).path("id").asText();
        if (mode.equals("TAKEAWAY") && status == 201) {
            // These existing scenarios exercise orders already open before the payment-first migration.
            db.sql("UPDATE dining_session SET takeaway_payment_first=false WHERE id=CAST(:id AS uuid)")
                    .param("id", id).update();
        }
        return id;
    }

    private static ObjectNode draft(String session, UUID dish) {
        var draft = object().put("sessionId", session);
        draft.set("visitAllergy", none());
        var line = draft.putArray("lines").addObject().put("clientLineId", UUID.randomUUID().toString())
                .put("menuItemId", dish.toString()).put("quantity", 1).put("preparationInstructions", "");
        line.set("allergy", none());
        line.putArray("selections");
        return draft;
    }

    private static ObjectNode none() { return object().put("kind", "NONE").put("other", "").set("allergens", array()); }

    @Test
    void estimatesMeasuredDraftAndAcceptedPreparationFromPostgres() throws Exception {
        String terminalToken = terminal(true);
        String session = session(terminalToken, "DINE_IN", 201);
        UUID menu = dish();
        var input = draft(session, menu);
        assertEquals("MISSING_PREP_PROFILE", json(send(terminalToken, "POST", "/wait-estimates", input, null), 200)
                .path("reason").asText());
        UUID station = db.sql("SELECT id FROM kitchen_station WHERE code='HOT'").query(UUID.class).single();
        db.sql("""
                INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds,upper_duration_seconds)
                VALUES (:menu,:station,120,180)
                """).param("menu", menu).param("station", station).update();
        var prior = db.sql("""
                SELECT id, preparation_status FROM accepted_order_item WHERE preparation_status IN ('RECEIVED','PREPARING')
                AND allergy_review_status IN ('NOT_REQUIRED','APPROVED_FOR_PREPARATION')
                """)
                .query((row, index) -> java.util.Map.entry(row.getObject(1, UUID.class), row.getString(2))).list();
        prior.forEach(row -> db.sql("UPDATE accepted_order_item SET preparation_status='READY' WHERE id=:id")
                .param("id", row.getKey()).update());
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String estimatePassword = token();
            String chef = staffWrite(manager, csrf, "POST", "", object().put("username", "estimate-chef").put("role", "CHEF").put("password", estimatePassword), 201)
                    .at("/account/id").asText();
            db.sql("UPDATE kitchen_station SET parallel_slots=2 WHERE id=:id").param("id", station).update();
            db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES (:station,CAST(:chef AS uuid))")
                    .param("station", station).param("chef", chef).update();
            db.sql("UPDATE staff_account SET available_until=NULL WHERE id=:chef").param("chef", PREP_CHEF).update();
            assertEquals("NO_CAPACITY", json(send(terminalToken, "POST", "/wait-estimates", input, null), 200).path("reason").asText());
            String estimateToken = kitchenSignIn(STAFF_TOKEN, "estimate-chef", estimatePassword);
            duty(estimateToken, 4, 1);
            ((ObjectNode) input.at("/lines/0")).put("quantity", 2);
            var estimate = json(send(terminalToken, "POST", "/wait-estimates", input, null), 200);
            assertEquals(4, estimate.path("minimumMinutes").asInt());
            assertEquals(6, estimate.path("maximumMinutes").asInt());
            var shiftRoute = "/chef-availability/" + chef;
            configWrite(manager, csrf, shiftRoute, object().put("minutes", 0).put("expectedVersion", 2), 200);
            assertEquals("NO_CAPACITY", json(send(terminalToken, "POST", "/wait-estimates", input, null), 200).path("reason").asText());
            duty(estimateToken, 4, 3);
            assertEquals(6, json(send(terminalToken, "POST", "/wait-estimates", input, null), 200).path("maximumMinutes").asInt());
            db.sql("UPDATE staff_account SET available_until=now()-interval '1 second' WHERE id=CAST(:chef AS uuid)")
                    .param("chef", chef).update();
            assertEquals("NO_CAPACITY", json(send(terminalToken, "POST", "/wait-estimates", input, null), 200).path("reason").asText());
            var stationRows = json(manager.send(request("/admin/stations", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(0, stationRows.valueStream().filter(row -> station.toString().equals(row.path("id").asText()))
                    .findFirst().orElseThrow().path("qualifiedAvailableChefs").asInt());
            duty(estimateToken, 12, 4);
            UUID secondMenu = dish();
            UUID secondStation = db.sql("SELECT id FROM kitchen_station WHERE code='COLD'").query(UUID.class).single();
            db.sql("UPDATE kitchen_station SET parallel_slots=2 WHERE id=:id").param("id", secondStation).update();
            db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES (:station,CAST(:chef AS uuid))")
                    .param("station", secondStation).param("chef", chef).update();
            db.sql("""
                    INSERT INTO kitchen_prep_profile(menu_item_id,station_id,duration_seconds,upper_duration_seconds)
                    VALUES (:menu,:station,120,180)
                    """).param("menu", secondMenu).param("station", secondStation).update();
            var both = input.deepCopy();
            both.withArray("lines").add(draft(session, secondMenu).at("/lines/0"));
            assertEquals(9, json(send(terminalToken, "POST", "/wait-estimates", both, null), 200).path("maximumMinutes").asInt());
            String specialistPassword = token();
            String secondChef = staffWrite(manager, csrf, "POST", "", object().put("username", "estimate-specialist")
                    .put("role", "CHEF").put("password", specialistPassword), 201).at("/account/id").asText();
            db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES (:station,CAST(:chef AS uuid))")
                    .param("station", secondStation).param("chef", secondChef).update();
            String specialistToken = kitchenSignIn(STAFF_TOKEN, "estimate-specialist", specialistPassword);
            duty(specialistToken, 4, 1);
            assertEquals(6, json(send(terminalToken, "POST", "/wait-estimates", both, null), 200).path("maximumMinutes").asInt());
            db.sql("INSERT INTO kitchen_station_chef(station_id,chef_id) VALUES (:station,CAST(:chef AS uuid))")
                    .param("station", station).param("chef", secondChef).update();
            var allocated = json(send(terminalToken, "POST", "/orders", submitBody(input,
                    json(send(terminalToken, "POST", "/order-quotes", input, null), 200)), UUID.randomUUID()), 201);
            String allocatedEstimate = "/orders/" + allocated.path("id").asText() + "/wait-estimate";
            String allocations = "/kitchen/items/" + allocated.at("/lines/0/id").asText() + "/allocations";
            json(send(estimateToken, "POST", allocations, object().put("quantity", 1).put("expectedVersion", 1), null), 200);
            json(send(specialistToken, "POST", allocations, object().put("quantity", 1).put("expectedVersion", 2), null), 200);
            assertEquals(3, get(terminalToken, allocatedEstimate, 200).path("maximumMinutes").asInt());
            for (String personal : java.util.List.of(estimateToken, specialistToken)) {
                String allocation = get(personal, allocations, 200).at("/allocations/0/id").asText();
                String route = allocations + "/" + allocation;
                json(send(personal, "PATCH", route, object().put("action", "STARTED").put("expectedVersion", 1), null), 200);
                if (personal.equals(specialistToken)) {
                    db.sql("UPDATE order_item_allocation SET started_at=now()-interval '75 seconds' WHERE id=CAST(:id AS uuid)")
                            .param("id", allocation).update();
                    assertEquals(2, get(terminalToken, allocatedEstimate, 200).path("maximumMinutes").asInt());
                }
                json(send(personal, "PATCH", route, object().put("action", "READY").put("expectedVersion", 2), null), 200);
            }
            db.sql("DELETE FROM kitchen_station_chef WHERE station_id=:station AND chef_id=CAST(:chef AS uuid)")
                    .param("station", station).param("chef", secondChef).update();
            var quote = json(send(terminalToken, "POST", "/order-quotes", input, null), 200);
            var accepted = json(send(terminalToken, "POST", "/orders", submitBody(input, quote), UUID.randomUUID()), 201);
            String path = "/orders/" + accepted.path("id").asText() + "/wait-estimate";
            String item = accepted.at("/lines/0/id").asText();
            assertEquals(6, get(terminalToken, path, 200).path("maximumMinutes").asInt());
            problem(send(terminal(true), "GET", path, null, null), 404, "NOT_FOUND");
            String later = submitNew(terminalToken, session, menu);
            String laterEstimate = "/orders/" + later + "/wait-estimate";
            assertEquals(9, get(terminalToken, laterEstimate, 200).path("maximumMinutes").asInt());
            var rush = object().put("priority", "RUSH").put("reason", "Timing fixture").put("expectedVersion", 1);
            json(manager.send(managerPost("/admin/orders/" + later + "/rush", csrf, rush), HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(3, get(terminalToken, laterEstimate, 200).path("maximumMinutes").asInt());
            patch(item, "PREPARING", 1, 200);
            db.sql("UPDATE staff_account SET available_until=now()+interval '1 hour' WHERE id=:chef")
                    .param("chef", PREP_CHEF).update();
            db.sql("UPDATE accepted_order_item SET preparation_started_at=now() - interval '2 minutes' WHERE id=CAST(:id AS uuid)")
                    .param("id", item).update();
            assertEquals(4, get(terminalToken, path, 200).path("maximumMinutes").asInt());
            patch(item, "READY", 2, 200);
            assertEquals(0, get(terminalToken, path, 200).path("maximumMinutes").asInt());
            int priorDraftMinutes = json(send(terminalToken, "POST", "/wait-estimates", input, null), 200)
                    .path("maximumMinutes").asInt();
            var menuRows = json(manager.send(request("/admin/catalog", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200).path("items");
            var edit = (ObjectNode) menuRows.valueStream().filter(row -> menu.toString().equals(row.path("id").asText()))
                    .findFirst().orElseThrow().deepCopy();
            edit.put("expectedVersion", edit.path("version").asLong());
            var revised = (ObjectNode) edit.path("preparation");
            revised.put("durationSeconds", 300).put("upperDurationSeconds", 420);
            configWrite(manager, csrf, "/menu-items/" + menu, edit, 200);
            int newDraftMinutes = json(send(terminalToken, "POST", "/wait-estimates", input, null), 200)
                    .path("maximumMinutes").asInt();
            assertTrue(newDraftMinutes > priorDraftMinutes);
            assertEquals(3, get(terminalToken, laterEstimate, 200).path("maximumMinutes").asInt());
            input.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
            assertEquals("ALLERGY_REVIEW", json(send(terminalToken, "POST", "/wait-estimates", input, null), 200).path("reason").asText());
        } finally {
            prior.forEach(row -> db.sql("UPDATE accepted_order_item SET preparation_status=:state WHERE id=:id")
                    .param("state", row.getValue()).param("id", row.getKey()).update());
        }
    }

    private static ObjectNode submitBody(ObjectNode draft, JsonNode quote) {
        return draft.deepCopy().put("quoteId", quote.path("quoteId").asText()).put("allergyReviewed", true);
    }

    private static String submitNew(String terminal, String session, UUID dish) throws Exception {
        ObjectNode draft = draft(session, dish);
        JsonNode quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        return json(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 201)
                .path("id").asText();
    }

    @Test
    void quotesTwoTeasAt470ShillingsWithoutRecordingAnOrder() throws Exception {
        String customer = terminal(true);
        String visit = session(customer, "DINE_IN", 201);
        UUID first = dish(), second = dish();
        db.sql("UPDATE catalog_item SET name='Ginger Lemon Infusion',price=220 WHERE id=:id").param("id", first).update();
        db.sql("UPDATE catalog_item SET name='Kenyan Masala Chai',price=250 WHERE id=:id").param("id", second).update();
        var input = draft(visit, first);
        input.withObject("/visitAllergy").put("kind", "UNREVIEWED");
        input.withArray("lines").add(draft(visit, second).at("/lines/0"));
        var quote = json(send(customer, "POST", "/order-quotes", input, null), 200);
        assertEquals(47000, quote.at("/totals/totalMinor").asLong());
        assertEquals(0, get(customer, "/sessions/" + visit + "/bill", 200).withArray("orders").size());
    }

    @Test
    void tableAssignedWaiterCanCollectOnlyWithExplicitTakeawayPermission() throws Exception {
        String terminal = terminal(true);
        String visit = session(terminal, "TAKEAWAY", 201);
        String reference = get(terminal, "/sessions/" + visit, 200).path("pickupReference").asText();
        assertTrue(reference.matches("P-[0-9]{3,}"));
        String other = terminal(true);
        String otherVisit = session(other, "TAKEAWAY", 201);
        assertNotEquals(reference, get(other, "/sessions/" + otherVisit, 200).path("pickupReference").asText());
        String order = submitNew(terminal, visit, dish());
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            String password = token();
            String waiter = kitchenAccount(manager, csrf, "pickup-waiter", "WAITER", password);
            String workstation = issueWorkstation(manager, csrf, "Pickup station").path("bearerToken").asText();
            String personal = kitchenSignIn(workstation, "pickup-waiter", password);
            var area = object().put("expectedVersion", 1).put("takeawayAllowed", false);
            area.putArray("tableIds").add(TABLE.toString());
            configWrite(manager, csrf, "/service-duty/" + waiter, area, 200);
            String handoff = "/kitchen/orders/" + order + "/handoff";
            assertFalse(get(personal, "/kitchen/orders", 200).path("tickets").valueStream()
                    .anyMatch(entry -> order.equals(entry.at("/order/id").asText())));
            problem(send(personal, "POST", handoff, transition("COLLECTED", 3), null), 409, "WAITER_NOT_AVAILABLE");
            duty(personal, 8, 2);
            problem(send(personal, "POST", handoff, transition("COLLECTED", 3), null), 409, "WAITER_NOT_AVAILABLE");
            assertEquals("READY", get(terminal, "/orders/" + order, 200).path("status").asText());
            configWrite(manager, csrf, "/service-duty/" + waiter,
                    area.put("expectedVersion", 3).put("takeawayAllowed", true), 200);
            String prefix = "/sessions/" + visit;
            long billVersion = get(terminal, prefix + "/payable-balance", 200).path("billVersion").asLong();
            var attempt = json(send(terminal, "POST", prefix + "/payments",
                    object().put("method", "CASH").put("expectedBillVersion", billVersion), UUID.randomUUID()), 201);
            collectManagerCash(manager, csrf, attempt.path("id").asText());
            var paid = json(manager.send(managerPost("/admin/payments/" + attempt.path("id").asText()
                    + "/review-cash", csrf, object().put("expectedVersion", 2).put("expectedBillVersion", billVersion)),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals("OPEN", get(terminal, prefix, 200).path("status").asText());
            assertTrue(get(personal, "/kitchen/orders", 200).path("tickets").valueStream()
                    .anyMatch(entry -> order.equals(entry.at("/order/id").asText())));
            var collected = json(send(personal, "POST", handoff, transition("COLLECTED", 3), null), 200);
            assertEquals(waiter, collected.at("/handoff/actorStaffId").asText());
            assertEquals("pickup-waiter", collected.at("/handoff/actor").asText());
            assertEquals("COLLECTED", collected.at("/handoff/status").asText());
            assertEquals(reference, collected.path("serviceDestination").asText());
            assertTrue(get(personal, "/kitchen/orders", 200).path("recentHandoffs").valueStream()
                    .anyMatch(entry -> order.equals(entry.at("/order/id").asText())
                            && "COLLECTED".equals(entry.at("/order/status").asText())));
            configWrite(manager, csrf, "/service-duty/" + waiter,
                    area.put("expectedVersion", 4).put("takeawayAllowed", false), 200);
            assertFalse(get(personal, "/kitchen/orders", 200).path("recentHandoffs").valueStream()
                    .anyMatch(entry -> order.equals(entry.at("/order/id").asText())));
            assertEquals("CLOSED", get(terminal, prefix, 200).path("status").asText());
            assertEquals(reference, get(terminal, prefix + "/receipts/" + paid.path("receiptId").asText(), 200)
                    .at("/service/pickupReference").asText());
        }
    }

    @Test
    void expiredVisitsCanSettleButCannotBeReplacedOrAcceptNewOrders() throws Exception {
        for (String stored : java.util.List.of("OPEN", "EXPIRED")) {
            String terminal = terminal(true);
            String visit = session(terminal, "DINE_IN", 201);
            String prefix = "/sessions/" + visit;
            UUID menu = dish();
            String order = submitNew(terminal, visit, menu);
            db.sql("""
                    UPDATE dining_session SET status=:status, expires_at=created_at+interval '1 millisecond'
                    WHERE id=CAST(:visit AS uuid)
                    """).param("status", stored).param("visit", visit).update();
            var resumed = json(send(terminal, "POST", "/sessions", object().put("mode", "DINE_IN"), null), 200);
            assertEquals(visit, resumed.path("id").asText());
            assertEquals("EXPIRED", resumed.path("status").asText());
            problem(send(terminal, "POST", "/sessions", object().put("mode", "TAKEAWAY"), null),
                    409, "SESSION_MODE_CONFLICT");
            problem(send(terminal, "POST", "/order-quotes", draft(visit, menu), null), 409, "SESSION_EXPIRED");
            long version = get(terminal, prefix + "/payable-balance", 200).path("billVersion").asLong();
            var cash = object().put("method", "CASH").put("expectedBillVersion", version);
            UUID key = UUID.randomUUID();
            String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
            patch(item, "PREPARING", 1, 200);
            patch(item, "READY", 2, 200);
            json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
            var pending = json(send(terminal, "POST", prefix + "/payments", cash, key), 201);
            assertEquals(pending, json(send(terminal, "POST", prefix + "/payments", cash, key), 200));
            problem(send(terminal(true), "POST", prefix + "/payments", cash, key), 404, "NOT_FOUND");
            try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
                managerLogin(manager);
                String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
                collectManagerCash(manager, csrf, pending.path("id").asText());
                var call = managerPost("/admin/payments/" + pending.path("id").asText() + "/review-cash", csrf,
                        object().put("expectedVersion", 2).put("expectedBillVersion", version));
                assertEquals("SUCCEEDED", json(manager.send(call, HttpResponse.BodyHandlers.ofString()), 200).path("status").asText());
            }
            assertEquals("CLOSED", json(send(terminal, "POST", prefix + "/close",
                    object().put("expectedBillVersion", version + 1), null), 200).path("status").asText());
            assertNotEquals(visit, session(terminal, "TAKEAWAY", 201));
        }
    }

    @Test
    void switchesEmptyVisitsAndTracksDistinctOrdersAcrossModes() throws Exception {
        String terminal = terminal(true);
        String initial = session(terminal, "DINE_IN", 201);
        String takeaway = session(terminal, "TAKEAWAY", 201);
        assertEquals("CLOSED", get(terminal, "/sessions/" + initial, 200).path("status").asText());
        String dineIn = session(terminal, "DINE_IN", 201);
        assertEquals("CLOSED", get(terminal, "/sessions/" + takeaway, 200).path("status").asText());
        UUID dish = dish();
        String first = submitNew(terminal, dineIn, dish);
        String second = submitNew(terminal, dineIn, dish);
        String other = terminal(true);
        String otherVisit = session(other, "TAKEAWAY", 201);
        String third = submitNew(other, otherVisit, dish);
        String thirdNumber = get(other, "/orders/" + third, 200).path("orderNumber").asText();
        assertTrue(thirdNumber.matches("#[0-9]+"));
        String firstNumber = get(terminal, "/orders/" + first, 200).path("orderNumber").asText();
        String secondNumber = get(terminal, "/orders/" + second, 200).path("orderNumber").asText();
        assertTrue(firstNumber.matches("#[0-9]+"));
        assertTrue(secondNumber.matches("#[0-9]+"));
        assertNotEquals(firstNumber, secondNumber);
        assertNotEquals(firstNumber, thirdNumber);
        assertNotEquals(secondNumber, thirdNumber);
        var cash = object().put("method", "CASH");
        String dineBase = "/sessions/" + dineIn;
        String takeBase = "/sessions/" + otherVisit;
        String pickup = get(other, takeBase, 200).path("pickupReference").asText();
        serve(terminal, first);
        serve(terminal, second);
        var dinePayment = json(send(terminal, "POST", dineBase + "/payments", cash.deepCopy()
                .put("expectedBillVersion", get(terminal, dineBase + "/payable-balance", 200).path("billVersion").asLong()),
                UUID.randomUUID()), 201);
        var takePayment = json(send(other, "POST", takeBase + "/payments", cash.deepCopy()
                .put("expectedBillVersion", get(other, takeBase + "/payable-balance", 200).path("billVersion").asLong()),
                UUID.randomUUID()), 201);
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            var queue = json(manager.send(request("/admin/payments", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            var payments = new java.util.HashMap<String, JsonNode>();
            queue.forEach(entry -> payments.put(entry.path("id").asText(), entry));
            var export = System.getenv("ROSE_TEST_PAYMENT_CONTRACT_DIR");
            if (export != null) java.nio.file.Files.writeString(java.nio.file.Path.of(export, "cash-queue.json"), queue.toString());
            var dineEntry = payments.get(dinePayment.path("id").asText());
            assertEquals("07", dineEntry.at("/service/tableNumber").asText());
            assertEquals(2, dineEntry.path("orders").size());
            assertEquals(firstNumber, dineEntry.at("/orders/0/orderNumber").asText());
            assertEquals(secondNumber, dineEntry.at("/orders/1/orderNumber").asText());
            var takeEntry = payments.get(takePayment.path("id").asText());
            assertFalse(pickup.isBlank());
            assertEquals(pickup, takeEntry.at("/service/pickupReference").asText());
            assertEquals(thirdNumber, takeEntry.at("/orders/0/orderNumber").asText());
        }
    }

    private static void serve(String terminal, String order) throws Exception {
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
    }

    @Test
    void settlesCashOnceWithImmutableReceiptAndKeepsReviewEligibilityAfterClosing() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "DINE_IN", 201);
        String prefix = "/sessions/" + session;
        UUID menu = dish();
        String order = submitNew(terminal, session, menu);
        var draft = draft(session, menu);
        var quote = json(send(terminal, "POST", "/order-quotes", draft, null), 200);
        var balance = get(terminal, prefix + "/payable-balance", 200);
        long version = balance.path("billVersion").asLong();
        assertEquals(21025, balance.path("outstandingMinor").asLong());
        var request = object().put("method", "CASH").put("expectedBillVersion", version);
        var key = UUID.randomUUID();
        problem(send(terminal, "POST", prefix + "/payments", request.deepCopy().put("method", "MPESA"), key),
                422, "PAYMENT_METHOD_UNAVAILABLE");
        String item = get(terminal, "/orders/" + order, 200).at("/lines/0/id").asText();
        patch(item, "PREPARING", 1, 200);
        patch(item, "READY", 2, 200);
        problem(send(terminal, "POST", prefix + "/close",
                object().put("intent", "START_NEW_CUSTOMER").put("expectedBillVersion", version), null), 409, "HANDOFF_REQUIRED");
        json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
        var attempt = json(send(terminal, "POST", prefix + "/payments", request, key), 201);
        problem(send(terminal, "POST", prefix + "/close",
                object().put("intent", "START_NEW_CUSTOMER").put("expectedBillVersion", version), null), 409, "PAYMENT_PENDING");
        assertEquals(attempt, json(send(terminal, "POST", prefix + "/payments", request, key), 200));
        problem(send(terminal, "POST", prefix + "/payments", request, UUID.randomUUID()), 409, "PAYMENT_PENDING");
        problem(send(terminal, "POST", "/orders", submitBody(draft, quote), UUID.randomUUID()), 409, "PAYMENT_PENDING");
        String payment = attempt.path("id").asText();
        String path = "/admin/payments/" + payment + "/review-cash";
        var confirmation = object().put("expectedVersion", 2).put("expectedBillVersion", version);
        assertEquals(403, send(STAFF_TOKEN, "POST", path, confirmation, null).statusCode());
        problem(send(terminal(true), "GET", prefix + "/payments/" + payment, null, null), 404, "NOT_FOUND");
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            var queue = json(manager.send(request("/admin/payments", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            var listed = java.util.stream.StreamSupport.stream(queue.spliterator(), false)
                    .filter(entry -> payment.equals(entry.path("id").asText())).findFirst().orElseThrow();
            assertEquals("DINE_IN", listed.at("/service/mode").asText());
            assertEquals("07", listed.at("/service/tableNumber").asText());
            assertEquals(order, listed.at("/orders/0/orderId").asText());
            assertEquals(get(terminal, "/orders/" + order, 200).path("orderNumber"), listed.at("/orders/0/orderNumber"));
            problem(manager.send(managerPost(path, csrf, confirmation), HttpResponse.BodyHandlers.ofString()),
                    409, "CASH_SETTLEMENT_REQUIRED");
            String collectPath = "/kitchen/cash-payments/" + payment;
            var tender = object().put("expectedVersion", 1).put("receivedMinor", 22000);
            problem(send(STAFF_TOKEN, "POST", collectPath, tender, null), 403, "FORBIDDEN");
            problem(send(HANDOFF_TOKEN, "POST", collectPath, tender.deepCopy().put("expectedVersion", 2), null),
                    409, "VERSION_CONFLICT");
            problem(send(HANDOFF_TOKEN, "POST", collectPath, tender.deepCopy().put("receivedMinor", 20000), null),
                    422, "INSUFFICIENT_CASH");
            try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var one = workers.submit(() -> send(HANDOFF_TOKEN, "POST", collectPath, tender, null));
                var two = workers.submit(() -> send(HANDOFF_TOKEN, "POST", collectPath, tender, null));
                var recorded = json(one.get(), 200);
                assertEquals(recorded, json(two.get(), 200));
                assertEquals("SUCCEEDED", recorded.path("status").asText());
                assertEquals("WAITER", recorded.at("/collection/role").asText());
                assertEquals(975, recorded.at("/collection/changeMinor").asLong());
                assertTrue(recorded.hasNonNull("receiptId"));
            }
            problem(send(HANDOFF_TOKEN, "POST", collectPath, tender.deepCopy().put("receivedMinor", 23000), null),
                    409, "CASH_ALREADY_COLLECTED");
            problem(send(terminal, "POST", prefix + "/payments/" + payment + "/cancel",
                    object().put("expectedVersion", 1), null), 409, "VERSION_CONFLICT");
            var settledBeforeReview = get(terminal, prefix + "/payments/" + payment, 200);
            assertEquals("SUCCEEDED", settledBeforeReview.path("status").asText());
            var originalReceipt = get(terminal, prefix + "/receipts/" + settledBeforeReview.path("receiptId").asText(), 200);
            assertEquals(1, db.sql("SELECT count(*) FROM payment_receipt WHERE payment_id=CAST(:id AS uuid)")
                    .param("id", payment).query(Integer.class).single());
            problem(manager.send(managerPost(path, csrf, confirmation.deepCopy().put("expectedVersion", 1)),
                    HttpResponse.BodyHandlers.ofString()), 409, "VERSION_CONFLICT");
            var call = managerPost(path, csrf, confirmation);
            var first = manager.sendAsync(call, HttpResponse.BodyHandlers.ofString());
            var second = manager.sendAsync(call, HttpResponse.BodyHandlers.ofString());
            var paid = json(first.get(10, TimeUnit.SECONDS), 200);
            assertEquals(paid, json(second.get(10, TimeUnit.SECONDS), 200));
            assertEquals("SUCCEEDED", paid.path("status").asText());
            assertEquals("OPEN", get(terminal, prefix, 200).path("status").asText());
            assertTrue(get(terminal, prefix + "/payable-balance", 200).path("readyToFinish").asBoolean());
            String receipt = paid.path("receiptId").asText();
            var document = get(terminal, prefix + "/receipts/" + receipt, 200);
            assertEquals(originalReceipt, document);
            assertEquals(settledBeforeReview.path("version"), paid.path("version"));
            assertTrue(paid.at("/review/reviewedAt").isTextual());
            var export = System.getenv("ROSE_TEST_PAYMENT_CONTRACT_DIR");
            if (export != null) java.nio.file.Files.writeString(java.nio.file.Path.of(export, "receipt.json"), document.toString());
            assertEquals(21025, document.path("amountMinor").asLong());
            assertEquals(order, document.at("/lines/0/orderId").asText());
            assertThrows(org.springframework.dao.DataAccessException.class, () -> db.sql("""
                    UPDATE payment_receipt SET receipt='{}' WHERE id=CAST(:id AS uuid)
                    """).param("id", receipt).update());
            assertEquals(0, get(terminal, prefix + "/payable-balance", 200).path("outstandingMinor").asLong());
            var closeInput = object().put("expectedBillVersion", version + 1);
            String ownedClose = prefix + "/close";
            problem(send(terminal, "POST", ownedClose, closeInput.deepCopy().put("intent", "START_NEW_CUSTOMER"), null),
                    409, "USE_FINISH_VISIT");
            var resumeCompletion = object().put("mode", "DINE_IN").put("intent", "RESUME_COMPLETION");
            var resumed = json(send(terminal, "POST", "/sessions", resumeCompletion, null), 200);
            assertEquals(session, resumed.path("id").asText());
            assertEquals("OPEN", resumed.path("status").asText());
            problem(send(terminal, "POST", "/sessions", resumeCompletion.deepCopy().put("mode", "TAKEAWAY"), null),
                    409, "SESSION_MODE_CONFLICT");
            problem(send(terminal(true), "POST", ownedClose, closeInput, null), 404, "NOT_FOUND");
            var closed = json(send(terminal, "POST", ownedClose, closeInput, null), 200);
            assertEquals("CLOSED", closed.path("status").asText());
            assertEquals(closed, json(send(terminal, "POST", ownedClose, closeInput, null), 200));
            assertTrue(get(terminal, prefix + "/review", 200).path("eligible").asBoolean());
            String fresh = session(terminal, "DINE_IN", 201);
            assertNotEquals(session, fresh);
            assertEquals("07", get(terminal, "/sessions/" + fresh, 200).at("/table/displayNumber").asText());
            // Model a V27 settlement left open before a subsequent visit was started.
            db.sql("DELETE FROM dining_session_closure WHERE session_id=CAST(:id AS uuid)")
                    .param("id", session).update();
            db.sql("UPDATE dining_session SET status='EXPIRED',closed_at=NULL WHERE id=CAST(:id AS uuid)")
                    .param("id", session).update();
            assertEquals(fresh, session(terminal, "DINE_IN", 200));
            assertEquals("CLOSED", get(terminal, prefix, 200).path("status").asText());
            problem(send(terminal, "GET", "/orders/" + order, null, null), 404, "NOT_FOUND");
            problem(send(terminal, "GET", prefix + "/receipts/" + receipt, null, null), 404, "NOT_FOUND");
            problem(send(terminal, "GET", prefix + "/payments/" + payment, null, null), 404, "NOT_FOUND");
            problem(send(terminal, "GET", prefix + "/payable-balance", null, null), 404, "NOT_FOUND");
            verifyReceiptRecovery(manager, csrf, session, receipt, document);
            var detail = json(manager.send(request("/admin/orders/" + order, null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals("SUCCESSFUL", detail.at("/order/paymentStatus").asText());
            assertEquals(receipt, detail.at("/payments/0/receipt/number").asText());
            assertEquals("WAITER", detail.at("/payments/0/cash/role").asText());
            assertEquals(22000, detail.at("/payments/0/cash/receivedMinor").asLong());
            var audit = json(manager.send(request("/admin/orders/" + order + "/audit", null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(2, audit.path("events").valueStream()
                    .filter(event -> "Cash".equals(event.path("category").asText())).count());
            assertTrue(audit.path("events").valueStream().anyMatch(event ->
                    "REVIEWED".equals(event.path("action").asText()) && "MANAGER".equals(event.path("role").asText())));
            assertTrue(audit.path("events").valueStream().anyMatch(event ->
                    "Handoff".equals(event.path("category").asText()) && "WAITER".equals(event.path("role").asText())));

            assertTrue(detail.at("/payments/0/cash").hasNonNull("reviewer"));
            assertTrue(detail.at("/payments/0/cash").hasNonNull("reviewedAt"));
            assertEquals(0, detail.at("/sessionBill/outstandingMinor").asLong());
            var page = json(manager.send(request("/admin/orders?q=" + order, null).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals(21025, page.at("/summary/confirmedSalesMinor").asLong());
            assertEquals(0, page.at("/summary/outstandingMinor").asLong());
        }
    }

    private void verifyReceiptRecovery(HttpClient manager, String csrf, String session, String receipt,
                                       JsonNode document) throws Exception {
        String replacement = terminal(true);
        String unrelated = terminal(true);
        UUID receivingId = db.sql("SELECT terminal_id FROM ordering_credential WHERE token_sha256=:hash")
                .param("hash", digest(replacement)).query(UUID.class).single();
        String issue = "/admin/receipts/" + receipt + "/recovery";
        var input = object().put("sessionId", session).put("terminalId", receivingId.toString());
        var grant = json(manager.send(managerPost(issue, csrf, input), HttpResponse.BodyHandlers.ofString()), 201);
        problem(manager.send(managerPost(issue, csrf, input.deepCopy().put("sessionId", UUID.randomUUID().toString())),
                HttpResponse.BodyHandlers.ofString()), 404, "NOT_FOUND");
        var redeem = object().put("code", grant.path("code").asText()).put("redemptionKey", UUID.randomUUID().toString());
        String route = "/receipt-recovery/redeem";
        problem(send(replacement, "GET", "/sessions/" + session + "/payable-balance", null, null), 404, "NOT_FOUND");
        problem(send(unrelated, "POST", route, redeem, null), 404, "NOT_FOUND");
        assertEquals(403, send(STAFF_TOKEN, "POST", route, redeem, null).statusCode());
        problem(send(replacement, "POST", route, redeem.deepCopy().put("code", token()), null), 404, "NOT_FOUND");
        assertEquals(document, json(send(replacement, "POST", route, redeem, null), 200).path("receipt"));
        // A lost response can be retried with the same request key before acknowledgement.
        assertEquals(document, json(send(replacement, "POST", route, redeem, null), 200).path("receipt"));
        problem(send(replacement, "POST", route, redeem.deepCopy().put("redemptionKey", UUID.randomUUID().toString()),
                null), 404, "NOT_FOUND");
        assertTrue(json(send(replacement, "POST", "/receipt-recovery/complete", redeem, null), 200)
                .path("completed").asBoolean());
        problem(send(replacement, "POST", route, redeem, null), 404, "NOT_FOUND");
        problem(send(replacement, "GET", "/sessions/" + session + "/receipts/" + receipt, null, null), 404, "NOT_FOUND");

        var revoked = json(manager.send(managerPost(issue, csrf, input), HttpResponse.BodyHandlers.ofString()), 201);
        assertEquals(204, manager.send(managerPost("/admin/receipt-recovery/" + revoked.path("grantId").asText()
                + "/revoke", csrf, object()), HttpResponse.BodyHandlers.discarding()).statusCode());
        problem(send(replacement, "POST", route, redeem.deepCopy().put("code", revoked.path("code").asText()), null),
                404, "NOT_FOUND");
        var expired = json(manager.send(managerPost(issue, csrf, input), HttpResponse.BodyHandlers.ofString()), 201);
        db.sql("""
                UPDATE receipt_recovery_grant SET issued_at=now()-interval '6 minutes',expires_at=now()-interval '1 minute'
                WHERE id=:id
                """).param("id", UUID.fromString(expired.path("grantId").asText())).update();
        problem(send(replacement, "POST", route, redeem.deepCopy().put("code", expired.path("code").asText()), null),
                404, "NOT_FOUND");
        assertEquals(1, db.sql("SELECT count(*) FROM payment_receipt WHERE session_id=:session")
                .param("session", UUID.fromString(session)).query(Integer.class).single());
        assertEquals(1, db.sql("SELECT count(*) FROM payment_attempt WHERE session_id=:session")
                .param("session", UUID.fromString(session)).query(Integer.class).single());
        assertEquals(1, db.sql("""
                SELECT count(*) FROM receipt_recovery_grant
                WHERE id=:id AND redeemed_by IS NOT NULL AND completed_at IS NOT NULL AND issued_by <> ''
                """).param("id", UUID.fromString(grant.path("grantId").asText())).query(Integer.class).single());
        var live = json(manager.send(managerPost(issue, csrf, input), HttpResponse.BodyHandlers.ofString()), 201);
        db.sql("UPDATE ordering_credential SET revoked_at=now() WHERE token_sha256=:hash")
                .param("hash", digest(replacement)).update();
        problem(send(replacement, "POST", route, redeem.deepCopy().put("code", live.path("code").asText()), null),
                401, "UNAUTHENTICATED");
    }

    @Test
    void showcaseRegistrationIsRepeatSafeAndReassignmentKeepsVisitAndReceiptOwnership() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            var tables = new java.util.ArrayList<String>();
            for (int seat = 1; seat <= 5; seat++) {
                var input = object().put("displayNumber", "Showcase " + seat);
                var create = managerPost("/admin/tables", csrf, input);
                tables.add(json(manager.send(create, HttpResponse.BodyHandlers.ofString()), 201).path("id").asText());
                problem(manager.send(create, HttpResponse.BodyHandlers.ofString()), 409, "DUPLICATE_TABLE");
            }
            var devices = new java.util.ArrayList<JsonNode>();
            for (int index = 0; index < 3; index++) {
                var input = object().put("label", "Showcase device " + index).put("tableId", tables.get(index));
                var create = managerPost("/admin/terminals", csrf, input);
                devices.add(json(manager.send(create, HttpResponse.BodyHandlers.ofString()), 201));
                input.put("label", "showcase DEVICE " + index);
                problem(manager.send(managerPost("/admin/terminals", csrf, input), HttpResponse.BodyHandlers.ofString()),
                        409, "DUPLICATE_TERMINAL");
            }
            String workstation = issueWorkstation(manager, csrf, "Showcase pass").path("bearerToken").asText();
            var repeat = managerPost("/admin/kitchen-workstations", csrf, object().put("label", "showcase PASS"));
            assertEquals(409, manager.send(repeat, HttpResponse.BodyHandlers.discarding()).statusCode());
            get(workstation, "/kitchen/orders", 200);
            String first = devices.get(0).path("bearerToken").asText();
            String second = devices.get(1).path("bearerToken").asText();
            String third = devices.get(2).path("bearerToken").asText();
            var dineIn = object().put("mode", "DINE_IN");
            var firstVisit = client.sendAsync(http(first, "POST", "/sessions", dineIn, null), HttpResponse.BodyHandlers.ofString());
            var secondVisit = client.sendAsync(http(second, "POST", "/sessions", dineIn, null), HttpResponse.BodyHandlers.ofString());
            var visitA = json(firstVisit.get(10, TimeUnit.SECONDS), 201);
            var visitB = json(secondVisit.get(10, TimeUnit.SECONDS), 201);
            assertEquals(tables.get(0), visitA.at("/table/id").asText());
            assertEquals(tables.get(1), visitB.at("/table/id").asText());
            String session = visitA.path("id").asText();
            String prefix = "/sessions/" + session;
            problem(send(second, "GET", prefix, null, null), 404, "NOT_FOUND");
            String devicePath = "/terminals/" + devices.getFirst().path("id").asText();
            var move = object().put("label", "Showcase device 0").put("tableId", tables.get(3))
                    .put("enabled", true).put("expectedVersion", 1);
            assertEquals("ACTIVE_SESSION", configWrite(manager, csrf, devicePath, move, 409).path("code").asText());
            String order = submitNew(first, session, dish());
            String item = ticket(order).at("/order/lines/0/id").asText();
            patch(item, "PREPARING", 1, 200);
            patch(item, "READY", 2, 200);
            json(send(HANDOFF_TOKEN, "POST", "/kitchen/orders/" + order + "/handoff", transition("SERVED", 3), null), 200);
            long version = get(first, prefix + "/payable-balance", 200).path("billVersion").asLong();
            String payment = json(send(first, "POST", prefix + "/payments",
                    object().put("method", "CASH").put("expectedBillVersion", version), UUID.randomUUID()), 201)
                    .path("id").asText();
            assertEquals("ACTIVE_SESSION", configWrite(manager, csrf, devicePath, move, 409).path("code").asText());
            collectManagerCash(manager, csrf, payment);
            var confirmed = json(manager.send(managerPost("/admin/payments/" + payment + "/review-cash", csrf,
                    object().put("expectedVersion", 2).put("expectedBillVersion", version)), HttpResponse.BodyHandlers.ofString()), 200);
            String receipt = confirmed.path("receiptId").asText();
            json(manager.send(managerPost("/admin/sessions/" + session + "/close", csrf,
                    object().put("expectedBillVersion", version + 1)), HttpResponse.BodyHandlers.ofString()), 200);
            configWrite(manager, csrf, devicePath, move, 200);
            assertEquals(tables.get(3), get(first, "/device", 200).at("/table/id").asText());
            assertEquals(tables.get(3), json(send(first, "POST", "/sessions", dineIn, null), 201).at("/table/id").asText());
            configWrite(manager, csrf, "/terminals/" + devices.get(2).path("id").asText(), object().put("label", "Showcase device 2")
                    .put("tableId", tables.getFirst()).put("enabled", true).put("expectedVersion", 1), 200);
            assertEquals(tables.getFirst(), get(third, "/device", 200).at("/table/id").asText());
            problem(send(first, "GET", prefix + "/receipts/" + receipt, null, null), 404, "NOT_FOUND");
            for (String privateResource : java.util.List.of(prefix, prefix + "/payments/" + payment, prefix + "/receipts/" + receipt)) {
                problem(send(third, "GET", privateResource, null, null), 404, "NOT_FOUND");
            }
            db.sql("UPDATE ordering_credential SET expires_at=now()-interval '1 minute' WHERE token_sha256=:hash")
                    .param("hash", digest(third)).update();
            problem(send(third, "GET", "/device", null, null), 401, "UNAUTHENTICATED");
        }
    }

    @Test
    void managerRegistersAndSafelyDisablesTerminalsWithAuthoritativeVisitMonitoring() throws Exception {
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            var table = json(manager.send(managerPost("/admin/tables", csrf, object().put("displayNumber", "Managed 19")),
                    HttpResponse.BodyHandlers.ofString()), 201);
            String tableId = table.path("id").asText();
            var registered = json(manager.send(managerPost("/admin/terminals", csrf,
                    object().put("label", "Managed terminal").put("tableId", tableId)), HttpResponse.BodyHandlers.ofString()), 201);
            String bearer = registered.path("bearerToken").asText();
            String terminalId = registered.path("id").asText();
            assertEquals(tableId, get(bearer, "/device", 200).at("/table/id").asText());
            String session = session(bearer, "DINE_IN", 201);
            var sessions = json(manager.send(request("/admin/sessions", null).GET().build(), HttpResponse.BodyHandlers.ofString()), 200);
            assertTrue(sessions.toString().contains(session));
            var disable = object().put("label", "Managed terminal").put("tableId", tableId).put("enabled", false).put("expectedVersion", 1);
            configWrite(manager, csrf, "/terminals/" + terminalId, disable, 409);
            json(manager.send(managerPost("/admin/sessions/" + session + "/close", csrf, object().put("expectedBillVersion", 1)),
                    HttpResponse.BodyHandlers.ofString()), 200);
            configWrite(manager, csrf, "/terminals/" + terminalId, disable, 200);
            problem(send(bearer, "GET", "/device", null, null), 401, "UNAUTHENTICATED");
            var dashboard = json(manager.send(request("/admin/dashboard", null).GET().build(), HttpResponse.BodyHandlers.ofString()), 200);
            assertTrue(dashboard.path("activeDiningSessions").isIntegralNumber());
            assertTrue(dashboard.path("salesToday").asText().startsWith("KSh "));
        }
    }

    private void collectManagerCash(HttpClient manager, String csrf, String payment) throws Exception {
        long due = db.sql("SELECT amount_minor FROM payment_attempt WHERE id=CAST(:id AS uuid)")
                .param("id", payment).query(Long.class).single();
        var saved = json(manager.send(managerPost("/admin/payments/" + payment + "/collect-cash", csrf,
                object().put("expectedVersion", 1).put("receivedMinor", due)), HttpResponse.BodyHandlers.ofString()), 200);
        assertEquals("MANAGER", saved.at("/collection/role").asText());
        assertEquals("SUCCEEDED", saved.path("status").asText());
    }

    private static HttpRequest managerPost(String path, String csrf, JsonNode value) {
        return request(path, null).header("X-CSRF-TOKEN", csrf).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(value.toString())).build();
    }

    @Test
    void publishesVersionedCatalogTranslationsWithoutChangingAcceptedCatalogFields() throws Exception {
        UUID menu = dish();
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            var body = object().put("targetType", "DISH").put("targetId", menu.toString()).put("locale", "ar")
                    .put("name", "شاي").put("description", "مشروب ساخن").put("expectedVersion", 0);
            body.putObject("content").put("ingredient/Tea", "شاي")
                    .put("customization/sweetener", "مُحلٍ")
                    .put("choice/sweetener/honey", "عسل");
            assertEquals(1, configWrite(manager, csrf, "/translations", body, 200).path("version").asInt());
            configWrite(manager, csrf, "/translations", body, 409);
            var visible = json(send(null, "GET", "/menu-translations", null, null), 200).path("translations");
            assertTrue(visible.valueStream().anyMatch(row -> row.path("targetId").asText().equals(menu.toString())
                    && row.path("name").asText().equals("شاي")
                    && row.path("content").path("ingredient/Tea").asText().equals("شاي")));
            var oldClientUpdate = body.deepCopy().put("expectedVersion", 1).put("name", "شاي جديد");
            oldClientUpdate.remove("content");
            assertEquals(2, configWrite(manager, csrf, "/translations", oldClientUpdate, 200).path("version").asInt());
            var retained = json(send(null, "GET", "/menu-translations", null, null), 200).path("translations");
            assertTrue(retained.valueStream().anyMatch(row -> row.path("targetId").asText().equals(menu.toString())
                    && row.path("name").asText().equals("شاي جديد")
                    && row.path("content").path("ingredient/Tea").asText().equals("شاي")));
            var swahili = body.deepCopy().put("locale", "sw").put("name", "Chai").put("description", "Kinywaji cha moto");
            swahili.putObject("content").put("ingredient/Tea", "Chai")
                    .put("customization/sweetener", "Kiongeza utamu")
                    .put("choice/sweetener/honey", "Asali");
            assertEquals(1, configWrite(manager, csrf, "/translations", swahili, 200).path("version").asInt());
            assertTrue(json(send(null, "GET", "/menu-translations", null, null), 200).path("translations").valueStream()
                    .anyMatch(row -> row.path("targetId").asText().equals(menu.toString())
                            && row.path("locale").asText().equals("sw") && row.path("name").asText().equals("Chai")));
            assertEquals("Test tea", db.sql("SELECT name FROM catalog_item WHERE id=:id").param("id", menu).query(String.class).single());
            assertEquals(3L, db.sql("SELECT count(*) FROM catalog_translation_audit WHERE target_id=:id")
                    .param("id", menu).query(Long.class).single());
            assertEquals(401, send(STAFF_TOKEN, "GET", "/admin/translations", null, null).statusCode());
        }
    }

    @Test
    void blocksSettlementOnChefReviewAndRecordsAuthoritativeCashCancellationAndFailure() throws Exception {
        String terminal = terminal(true);
        String session = session(terminal, "TAKEAWAY", 201);
        String prefix = "/sessions/" + session;
        UUID menu = dish();
        var held = draft(session, menu);
        held.withObject("/visitAllergy").put("kind", "DISCLOSED").putArray("allergens").add("SOY");
        var quote = json(send(terminal, "POST", "/order-quotes", held, null), 200);
        var order = json(send(terminal, "POST", "/orders", submitBody(held, quote), UUID.randomUUID()), 201);
        var request = object().put("method", "CASH").put("expectedBillVersion", 2);
        problem(send(terminal, "POST", prefix + "/payments", request, UUID.randomUUID()), 409, "CHEF_DECISION_PENDING");
        String item = order.at("/lines/0/id").asText();
        json(send(CHEF_TOKEN, "POST", "/kitchen/items/" + item + "/allergy-review",
                object().put("decision", "APPROVE").put("reason", "Fixture verified controls").put("expectedVersion", 1), null), 200);
        var attempt = json(send(terminal, "POST", prefix + "/payments", request, UUID.randomUUID()), 201);
        String id = attempt.path("id").asText();
        var cancel = json(send(terminal, "POST", prefix + "/payments/" + id + "/cancel",
                object().put("expectedVersion", 1), null), 200);
        assertTrue(cancel.path("cancellationRequested").asBoolean());
        assertEquals("PENDING", cancel.path("status").asText());
        try (var manager = HttpClient.newBuilder().sslContext(tls.trust()).cookieHandler(new CookieManager()).build()) {
            managerLogin(manager);
            String csrf = manager.send(request("/admin/csrf", null).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
            var resolution = object().put("expectedVersion", 2).put("status", "CANCELLED").put("reason", "No cash received");
            var cancelled = json(manager.send(managerPost("/admin/payments/" + id + "/resolve-cash", csrf, resolution),
                    HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals("CANCELLED", cancelled.path("status").asText());
            var next = json(send(terminal, "POST", prefix + "/payments", request, UUID.randomUUID()), 201);
            var failed = json(manager.send(managerPost("/admin/payments/" + next.path("id").asText() + "/resolve-cash", csrf,
                    resolution.put("expectedVersion", 1).put("status", "FAILED")), HttpResponse.BodyHandlers.ofString()), 200);
            assertEquals("FAILED", failed.path("status").asText());
            assertTrue(failed.path("receiptId").isNull());
            assertEquals(21025, get(terminal, prefix + "/payable-balance", 200).path("outstandingMinor").asLong());
        }
    }

    private static JsonNode ticket(String order) throws Exception {
        for (JsonNode ticket : get(STAFF_TOKEN, "/kitchen/orders", 200).path("tickets")) {
            if (ticket.at("/order/id").asText().equals(order)) {
                return ticket;
            }
        }
        return fail("Expected the persisted order in the active Kitchen queue");
    }

    private static String itemPath(String id) { return "/kitchen/items/" + id + "/status"; }

    private static ObjectNode transition(String state, int version) {
        return object().put("status", state).put("expectedVersion", version);
    }

    private static JsonNode patch(String item, String state, int version, int status) throws Exception {
        var id = UUID.fromString(item);
        db.sql("""
                UPDATE accepted_order_item SET claimed_by=:chef,
                    station_id=COALESCE(station_id,(SELECT id FROM kitchen_station WHERE code='HOT')),
                    planned_duration_seconds=COALESCE(planned_duration_seconds,60)
                WHERE id=:id
                """).param("chef", PREP_CHEF).param("id", id).update();
        db.sql("""
                INSERT INTO kitchen_station_chef(station_id,chef_id)
                SELECT station_id,:chef FROM accepted_order_item WHERE id=:id ON CONFLICT DO NOTHING
                """).param("chef", PREP_CHEF).param("id", id).update();
        db.sql("UPDATE staff_account SET available_until=now()+interval '1 minute' WHERE id=:chef")
                .param("chef", PREP_CHEF).update();
        return json(send(PREP_TOKEN, "PATCH", itemPath(item), transition(state, version), null), status);
    }

    private static JsonNode get(String token, String path, int status) throws Exception {
        return json(send(token, "GET", path, null, null), status);
    }

    private static HttpResponse<String> send(String token, String method, String path, JsonNode node, UUID key)
            throws Exception {
        return client.send(http(token, method, path, node, key), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest http(String token, String method, String path, JsonNode node, UUID key) {
        var builder = request(path, token);
        if (key != null) {
            builder.header("Idempotency-Key", key.toString());
        }
        return node == null ? builder.method(method, HttpRequest.BodyPublishers.noBody()).build()
                : builder.header("Content-Type", "application/json").method(method,
                        HttpRequest.BodyPublishers.ofString(node.toString())).build();
    }

    private static HttpRequest.Builder request(String path, String token) {
        var builder = HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + server.getWebServer().getPort()
                + "/api/v1" + path)).timeout(Duration.ofSeconds(15));
        return token == null ? builder : builder.header("Authorization", "Bearer " + token);
    }

    private static JsonNode json(HttpResponse<String> reply, int status) {
        assertEquals(status, reply.statusCode(), reply::body);
        return parse(reply.body());
    }

    private static void problem(HttpResponse<String> reply, int status, String code) {
        JsonNode body = json(reply, status);
        assertTrue(reply.headers().firstValue("Content-Type").orElse("").startsWith("application/problem+json"));
        assertEquals(code, body.path("code").asText());
        assertEquals(status, body.path("status").asInt());
        assertFalse(body.path("traceId").asText().isBlank());
    }
}
