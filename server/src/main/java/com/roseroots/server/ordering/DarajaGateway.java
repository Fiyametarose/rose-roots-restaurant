package com.roseroots.server.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.UUID;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import static com.roseroots.server.ordering.OrderingJson.*;

@Component
@Profile("catalog")
class DarajaGateway {
    static final String CALLBACK = "/api/v1/payments/daraja/callback";
    private static final URI SANDBOX = URI.create("https://sandbox.safaricom.co.ke");
    private static final String SHORTCODE = "174379";
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final Environment config;

    DarajaGateway(Environment config) { this.config = config; }

    boolean enabled() {
        return config.getProperty("ROSE_DARAJA_SANDBOX_ENABLED", Boolean.class, false)
                && configured("ROSE_DARAJA_CONSUMER_KEY") && configured("ROSE_DARAJA_CONSUMER_SECRET")
                && configured("ROSE_DARAJA_PASSKEY") && callbackOrigin() != null;
    }

    private boolean configured(String name) { return !config.getProperty(name, "").isBlank(); }

    private URI callbackOrigin() {
        try {
            URI uri = URI.create(config.getProperty("ROSE_DARAJA_CALLBACK_ORIGIN", ""));
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && (uri.getPath().isEmpty() || "/".equals(uri.getPath()))
                    && uri.getQuery() == null && uri.getFragment() == null ? uri : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    void validate(String phone, long minor) {
        if (!enabled()) throw new OrderingProblem(422, "PAYMENT_METHOD_UNAVAILABLE", "M-Pesa sandbox is unavailable.");
        if (phone == null || !phone.matches("254[17][0-9]{8}")) throw OrderingProblem.bad("Use a Kenyan phone number in 254 format.");
        if (!chargeable(minor)) {
            throw new OrderingProblem(422, "PAYMENT_METHOD_UNAVAILABLE", "The bill is outside the M-Pesa amount range.");
        }
    }

    static boolean chargeable(long billMinor) {
        return billMinor > 0 && billMinor <= MAX_SAFE / 100 * 100;
    }

    static long chargedMinor(long billMinor) {
        if (!chargeable(billMinor)) throw new IllegalArgumentException("Invalid M-Pesa bill.");
        return (billMinor + 99) / 100 * 100;
    }

    static void includeCharge(ObjectNode document, long billMinor) {
        long charged = chargedMinor(billMinor);
        document.put("chargedMinor", charged).put("roundingAdjustmentMinor", charged - billMinor);
    }

    JsonNode initiate(String token, UUID id, String phone, long minor) throws IOException, InterruptedException {
        return post("/mpesa/stkpush/v1/processrequest", token, signed()
                .put("TransactionType", "CustomerPayBillOnline").put("Amount", minor / 100)
                .put("PartyA", phone).put("PartyB", SHORTCODE).put("PhoneNumber", phone)
                .put("CallBackURL", callbackOrigin().resolve(CALLBACK + "/" + id).toString())
                .put("AccountReference", id.toString().replace("-", "").substring(0, 12))
                .put("TransactionDesc", "Rose Roots order"));
    }

    JsonNode query(String checkout) throws IOException, InterruptedException {
        return post("/mpesa/stkpushquery/v1/query", accessToken(), signed().put("CheckoutRequestID", checkout));
    }

    String accessToken() throws IOException, InterruptedException {
        var pair = config.getRequiredProperty("ROSE_DARAJA_CONSUMER_KEY") + ":"
                + config.getRequiredProperty("ROSE_DARAJA_CONSUMER_SECRET");
        var token = send(request("/oauth/v1/generate?grant_type=client_credentials")
                .header("Authorization", "Basic " + encoded(pair)).GET().build()).path("access_token").asText("");
        if (token.isBlank()) throw new IOException("Daraja authentication was unavailable.");
        return token;
    }

    private ObjectNode signed() {
        String timestamp = ZonedDateTime.now(ZoneId.of("Africa/Nairobi"))
                .format(DateTimeFormatter.ofPattern("uuuuMMddHHmmss", java.util.Locale.ROOT));
        return object().put("BusinessShortCode", SHORTCODE).put("Timestamp", timestamp)
                .put("Password", encoded(SHORTCODE + config.getRequiredProperty("ROSE_DARAJA_PASSKEY") + timestamp));
    }

    private JsonNode post(String path, String token, ObjectNode body) throws IOException, InterruptedException {
        return send(request(path).header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build());
    }

    private static HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(SANDBOX.resolve(path)).timeout(Duration.ofSeconds(12))
                .header("Accept", "application/json");
    }

    private JsonNode send(HttpRequest request) throws IOException, InterruptedException {
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) throw new IOException("Daraja request did not complete.");
        var result = parse(response.body());
        if (result == null || !result.isObject()) throw new IOException("Unexpected Daraja response.");
        return result;
    }

    private static String encoded(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
