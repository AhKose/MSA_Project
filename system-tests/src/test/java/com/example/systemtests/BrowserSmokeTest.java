package com.example.systemtests;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/**
 * Storefront user journeys against the running stack (http://localhost:8080), in headless Chromium.
 * Every asynchronous expectation uses Playwright's auto-retrying assertions with explicit timeouts (bounded polling).
 * Each test starts from freshly loaded demo stock and an empty browser profile (no cart).
 * Set -Dbrowser.headed=true to watch, -Dbrowser.channel=msedge|chrome to use an installed browser.
 */
@Tag("browser")
class BrowserSmokeTest {

    static final double UI_TIMEOUT_MS = 10_000;
    static final double NOTIFICATION_TIMEOUT_MS = Env.ASYNC_TIMEOUT.toMillis();
    static final Pattern ORDER_URL = Pattern.compile(".*/orders/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$");
    static final String CART_KEY = "msa-demo.cart";

    static Playwright playwright;
    static Browser browser;
    BrowserContext context;
    Page page;

    @BeforeAll
    static void launch() {
        playwright = Playwright.create();
        browser = playwright.chromium().launch(launchOptions());
        PlaywrightAssertions.setDefaultAssertionTimeout(UI_TIMEOUT_MS);
    }

    static BrowserType.LaunchOptions launchOptions() {
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(!Boolean.getBoolean("browser.headed"));
        String channel = System.getProperty("browser.channel");
        if (channel != null && !channel.isBlank()) {
            options.setChannel(channel);
        }
        return options;
    }

    @AfterAll
    static void shutdown() {
        if (playwright != null) {
            playwright.close();
        }
    }

    @BeforeEach
    void freshBrowserAndStock() {
        Compose.loadDemoData();
        context = browser.newContext(new Browser.NewContextOptions().setViewportSize(1280, 900));
        page = context.newPage();
    }

    @AfterEach
    void evidence(TestInfo info) throws Exception {
        Files.createDirectories(Env.ARTIFACTS_DIR);
        page.screenshot(new Page.ScreenshotOptions()
                .setPath(Env.ARTIFACTS_DIR.resolve(info.getTestMethod().orElseThrow().getName() + ".png"))
                .setFullPage(true));
        context.close();
    }

    // ---- journeys ----------------------------------------------------------------------------------------------

    @Test
    @DisplayName("product detail page: add an item; the cart survives navigation and refresh")
    void cartSurvivesNavigationAndRefresh() {
        page.navigate(Env.BASE_URL + "/products/KB-001");
        assertThat(page.getByTestId("product-name")).hasText("Mechanical keyboard");
        assertThat(page.getByTestId("product-description")).not().isEmpty();
        assertThat(page.getByTestId("product-availability")).hasText("25 in stock");
        assertThat(page.getByTestId("product-image")).hasAttribute("src", "/images/products/kb-001.svg");
        assertThat(page.getByTestId("product-image")).hasAttribute("alt", Pattern.compile(".*keyboard.*"));

        page.getByTestId("qty-increase").click();
        assertThat(page.getByTestId("qty-input")).hasValue("2");
        page.getByTestId("add-to-cart").click();
        assertThat(page.getByTestId("toast")).containsText("Added 2 × Mechanical keyboard");
        assertThat(page.getByTestId("cart-count")).hasText("2");

        // Navigate through the site with the header links.
        page.getByTestId("nav-shop").click();
        page.waitForURL(Env.BASE_URL + "/");
        assertThat(page.getByTestId("product-card-KB-001")).isVisible();
        assertThat(page.getByTestId("cart-count")).hasText("2");

        page.getByTestId("nav-cart").click();
        page.waitForURL(Env.BASE_URL + "/cart");
        assertThat(page.getByTestId("cart-qty-KB-001")).hasValue("2");

        // Refresh keeps the cart.
        page.reload();
        assertThat(page.getByTestId("cart-qty-KB-001")).hasValue("2");
        assertThat(page.getByTestId("cart-count")).hasText("2");

        // Change quantities and remove items.
        page.navigate(Env.BASE_URL + "/");
        page.getByTestId("add-MS-002").click();
        assertThat(page.getByTestId("cart-count")).hasText("3");
        page.getByTestId("nav-cart").click();
        page.getByTestId("cart-inc-MS-002").click();
        assertThat(page.getByTestId("cart-qty-MS-002")).hasValue("2");
        assertThat(page.getByTestId("cart-total-units")).hasText("4");
        page.getByTestId("cart-remove-MS-002").click();
        assertThat(page.getByTestId("cart-line-MS-002")).hasCount(0);
        assertThat(page.getByTestId("cart-count")).hasText("2");

        // Browser storage holds only product IDs and quantities.
        assertThat(storedCart()).isEqualTo(List.of(Map.of("sku", "KB-001", "quantity", 2)));

        page.getByTestId("cart-remove-KB-001").click();
        assertThat(page.getByTestId("cart-empty")).isVisible();
        assertThat(page.getByTestId("cart-count")).hasText("0");
    }

    @Test
    @DisplayName("checkout: server-side validation, confirmed order, exact stock change, notification for the same order ID")
    void checkoutConfirmsOrder() {
        Map<String, Api.Stock> before = Api.stock();
        addFromProductPage("KB-001", 2);
        addFromProductPage("MS-002", 1);

        page.getByTestId("nav-cart").click();
        page.getByTestId("go-to-checkout").click();
        page.waitForURL(Env.BASE_URL + "/checkout");
        assertThat(page.getByTestId("checkout-line-KB-001")).containsText("× 2");
        assertThat(page.getByTestId("checkout-line-MS-002")).containsText("× 1");

        // Empty form: the browser does not validate (novalidate); Orders does, and the UI shows its field errors.
        Response invalid = page.waitForResponse(r -> r.url().endsWith("/api/checkout"),
                () -> page.getByTestId("place-order").click());
        assertThat(invalid.status()).as("checkout with empty details").isEqualTo(400);
        assertThat(page.getByTestId("checkout-error-title")).hasText("Please check your details.");
        assertThat(page.getByTestId("error-email")).hasText("Enter your email address");
        assertThat(page.getByTestId("error-postalCode")).isVisible();
        page.getByTestId("field-email").fill("not-an-email");
        page.waitForResponse(r -> r.url().endsWith("/api/checkout"), () -> page.getByTestId("place-order").click());
        assertThat(page.getByTestId("error-email")).hasText("Enter a valid email address, like name@example.com");
        assertThat(page.getByTestId("cart-count")).hasText("3");

        Api.Contact contact = Api.Contact.unique();
        fillCheckout(contact);
        page.getByTestId("place-order").click();
        page.waitForURL(ORDER_URL);
        String orderId = orderIdFromUrl();

        assertThat(page.getByTestId("order-placed-banner")).isVisible();
        assertThat(page.getByTestId("order-id")).hasText(orderId);
        assertThat(page.getByTestId("order-status")).hasText("CONFIRMED");
        assertThat(page.getByTestId("order-item-name-KB-001")).hasText("Mechanical keyboard");
        assertThat(page.getByTestId("order-item-qty-KB-001")).hasText("× 2");
        assertThat(page.getByTestId("order-item-qty-MS-002")).hasText("× 1");
        assertThat(page.getByTestId("notification-order-id"))
                .hasText(orderId, new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
        assertThat(page.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");
        assertThat(page.getByTestId("notification-message")).containsText(orderId);
        assertThat(page.getByTestId("notification-pending")).isHidden();

        // Cart cleared after the confirmed order.
        assertThat(page.getByTestId("cart-count")).hasText("0");
        assertThat(page.evaluate("localStorage.getItem('" + CART_KEY + "')")).isNull();

        // Exact stock change, and nothing else changed.
        Map<String, Api.Stock> after = Api.stock();
        assertThat(after.get("KB-001")).as("KB-001 after checkout")
                .isEqualTo(new Api.Stock(before.get("KB-001").available() - 2, before.get("KB-001").reserved() + 2));
        assertThat(after.get("MS-002")).as("MS-002 after checkout")
                .isEqualTo(new Api.Stock(before.get("MS-002").available() - 1, before.get("MS-002").reserved() + 1));
        before.keySet().stream().filter(s -> !s.equals("KB-001") && !s.equals("MS-002"))
                .forEach(s -> assertThat(after.get(s)).as("untouched %s", s).isEqualTo(before.get(s)));
        assertThat(Api.get("/api/reservations/" + orderId).status()).isEqualTo(200);

        // The catalog shows the new availability.
        page.navigate(Env.BASE_URL + "/products/KB-001");
        assertThat(page.getByTestId("product-availability")).hasText("23 in stock");
    }

    @Test
    @DisplayName("checkout with insufficient stock: explained error, cart kept, no partial reservation, correction possible")
    void insufficientStockKeepsCart() {
        addFromProductPage("CB-005", 3); // all 3 available when added
        addFromProductPage("KB-001", 1);

        // Another customer buys one cable organizer after it was added to this cart.
        Api.Response other = Api.checkout(Map.of("CB-005", 1), Api.Contact.unique());
        assertThat(other.status()).as("other customer's checkout, body=%s", other.raw()).isEqualTo(201);
        Map<String, Api.Stock> snapshot = Api.stock();

        page.navigate(Env.BASE_URL + "/checkout");
        Api.Contact contact = Api.Contact.unique();
        fillCheckout(contact);
        Response rejected = page.waitForResponse(r -> r.url().endsWith("/api/checkout"),
                () -> page.getByTestId("place-order").click());
        assertThat(rejected.status()).as("checkout status").isEqualTo(409);
        UUID rejectedOrderId = UUID.fromString(json(rejected.text()).get("orderId").asText());

        assertThat(page.getByTestId("checkout-error-title"))
                .hasText("Some items are no longer available in the quantity you chose.");
        assertThat(page.getByTestId("checkout-shortage-CB-005"))
                .hasText("Cable organizer: you asked for 3, only 2 are available now.");
        assertThat(page.getByTestId("checkout-error")).containsText("your cart is unchanged");
        assertThat(page).hasURL(Env.BASE_URL + "/checkout");
        assertThat(page.getByTestId("field-email")).hasValue(contact.email()); // form kept in memory

        // Cart retained exactly; nothing reserved for any item of the rejected order.
        assertThat(storedCart()).containsExactly(Map.of("sku", "CB-005", "quantity", 3), Map.of("sku", "KB-001", "quantity", 1));
        assertThat(page.getByTestId("cart-count")).hasText("4");
        assertThat(Api.stock()).as("stock after the rejected checkout (no partial reservation)").isEqualTo(snapshot);
        assertThat(Api.get("/api/reservations/" + rejectedOrderId).status()).as("reservation for rejected order").isEqualTo(404);
        assertThat(Api.get("/api/orders/" + rejectedOrderId).body().get("status").asText()).isEqualTo("REJECTED");

        // Correct the cart and check out successfully.
        page.getByTestId("back-to-cart").click();
        page.waitForURL(Env.BASE_URL + "/cart");
        assertThat(page.getByTestId("cart-note-CB-005")).containsText("Only 2 available right now");
        page.getByTestId("cart-fix-CB-005").click();
        assertThat(page.getByTestId("cart-qty-CB-005")).hasValue("2");
        page.getByTestId("go-to-checkout").click();
        fillCheckout(contact);
        page.getByTestId("place-order").click();
        page.waitForURL(ORDER_URL);
        String orderId = orderIdFromUrl();
        assertThat(page.getByTestId("order-status")).hasText("CONFIRMED");
        assertThat(page.getByTestId("notification-order-id"))
                .hasText(orderId, new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));

        // The confirmed follow-up order passed through the same outbox and queue; the rejected one left no notification.
        assertThat(Api.notificationsFor(rejectedOrderId)).as("notifications for rejected order").isEmpty();
    }

    @Test
    @DisplayName("order detail page reopens by its direct URL in a fresh browser")
    void reopenOrderByDirectUrl() {
        Api.Response created = Api.checkout(Map.of("HB-004", 2, "DL-007", 1), Api.Contact.unique());
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();
        Api.awaitNotification(UUID.fromString(orderId));

        // A brand-new browser context: no cart, no session, only the URL.
        BrowserContext fresh = browser.newContext();
        try {
            Page direct = fresh.newPage();
            direct.navigate(Env.BASE_URL + "/orders/" + orderId);
            assertThat(direct.getByTestId("order-id")).hasText(orderId);
            assertThat(direct.getByTestId("order-status")).hasText("CONFIRMED");
            assertThat(direct.getByTestId("order-item-qty-HB-004")).hasText("× 2");
            assertThat(direct.getByTestId("order-item-name-DL-007")).hasText("LED desk lamp");
            assertThat(direct.getByTestId("notification-order-id")).hasText(orderId);
            assertThat(direct.getByTestId("order-placed-banner")).isHidden();

            direct.reload();
            assertThat(direct.getByTestId("order-status")).hasText("CONFIRMED");
            assertThat(direct.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");

            direct.navigate(Env.BASE_URL + "/orders/" + UUID.randomUUID());
            assertThat(direct.getByTestId("order-not-found")).isVisible();
        } finally {
            fresh.close();
        }
    }

    @Test
    @DisplayName("order page shows a pending state until the asynchronous notification exists")
    void pendingNotificationState() {
        Compose.stop("notifications");
        try {
            addFromProductPage("MN-003", 1);
            page.navigate(Env.BASE_URL + "/checkout");
            fillCheckout(Api.Contact.unique());
            page.getByTestId("place-order").click();
            page.waitForURL(ORDER_URL);
            String orderId = orderIdFromUrl();

            assertThat(page.getByTestId("order-status")).hasText("CONFIRMED");
            assertThat(page.getByTestId("notification-pending")).isVisible();
            page.waitForTimeout(2_000);
            assertThat(page.getByTestId("notification-pending")).isVisible();
            assertThat(page.getByTestId("notification")).isHidden();

            Compose.startAndWait("notifications");
            assertThat(page.getByTestId("notification-order-id"))
                    .hasText(orderId, new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
            assertThat(page.getByTestId("notification-pending")).isHidden();
        } finally {
            Compose.startAndWait("notifications");
        }
    }

    @Test
    @DisplayName("order detail page: cancel the whole order; status CANCELLED, stock restored, both notifications shown")
    void cancelOrderFromDetailPage() {
        Api.Response created = Api.checkout(Map.of("KB-001", 2, "MS-002", 1), Api.Contact.unique());
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();
        Map<String, Api.Stock> before = Api.stock();

        page.navigate(Env.BASE_URL + "/orders/" + orderId);
        assertThat(page.getByTestId("order-status")).hasText("CONFIRMED");
        assertThat(page.getByTestId("notification-type"))
                .hasText("ORDER_CONFIRMED", new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
        assertThat(page.getByTestId("cancel-notification")).isHidden();

        // Two steps: "Cancel order" asks for confirmation; "Keep order" changes nothing.
        page.getByTestId("cancel-order").click();
        assertThat(page.getByTestId("cancel-confirm")).isVisible();
        page.getByTestId("cancel-order-dismiss").click();
        assertThat(page.getByTestId("cancel-confirm")).isHidden();
        assertThat(page.getByTestId("order-status")).hasText("CONFIRMED");
        assertThat(Api.stock()).as("stock after 'Keep order'").isEqualTo(before);

        page.getByTestId("cancel-order").click();
        Response cancel = page.waitForResponse(r -> r.url().endsWith("/api/orders/" + orderId + "/cancel"),
                () -> page.getByTestId("cancel-order-confirm").click());
        assertThat(cancel.status()).as("cancel response").isEqualTo(200);
        assertThat(cancel.request().method()).isEqualTo("POST");

        assertThat(page.getByTestId("order-status")).hasText("CANCELLED");
        assertThat(page.getByTestId("order-title")).hasText("Order cancelled");
        assertThat(page.getByTestId("cancel-section")).isHidden();
        assertThat(page.getByTestId("order-item-qty-KB-001")).hasText("× 2");
        assertThat(page.getByTestId("cancel-notification-order-id"))
                .hasText(orderId, new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
        assertThat(page.getByTestId("cancel-notification-type")).hasText("ORDER_CANCELLED");
        assertThat(page.getByTestId("cancel-notification-message")).containsText(orderId);
        assertThat(page.getByTestId("cancel-notification-pending")).isHidden();
        // The confirmation notification is still shown.
        assertThat(page.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");
        assertThat(page.getByTestId("notification-order-id")).hasText(orderId);

        Map<String, Api.Stock> after = Api.stock();
        assertThat(after.get("KB-001")).as("KB-001 after cancel")
                .isEqualTo(new Api.Stock(before.get("KB-001").available() + 2, before.get("KB-001").reserved() - 2));
        assertThat(after.get("MS-002")).as("MS-002 after cancel")
                .isEqualTo(new Api.Stock(before.get("MS-002").available() + 1, before.get("MS-002").reserved() - 1));
        before.keySet().stream().filter(s -> !s.equals("KB-001") && !s.equals("MS-002"))
                .forEach(s -> assertThat(after.get(s)).as("untouched %s", s).isEqualTo(before.get(s)));

        // Reopening the URL shows the cancelled order, no cancel action, and both notifications.
        page.reload();
        assertThat(page.getByTestId("order-status")).hasText("CANCELLED");
        assertThat(page.getByTestId("cancel-section")).isHidden();
        assertThat(page.getByTestId("cancel-notification-type")).hasText("ORDER_CANCELLED");
        assertThat(page.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");
        assertThat(Api.notificationsFor(UUID.fromString(orderId), "ORDER_CANCELLED")).hasSize(1);
    }

    @Test
    @DisplayName("order detail page: cancellation accepted while Inventory is down shows 'in progress', then CANCELLED by itself")
    void pendingCancellationCompletesWithoutResubmitting() {
        Api.Response created = Api.checkout(Map.of("HB-004", 2), Api.Contact.unique());
        assertThat(created.status()).as("checkout, body=%s", created.raw()).isEqualTo(201);
        String orderId = created.body().get("orderId").asText();
        Map<String, Api.Stock> before = Api.stock();
        List<String> cancelRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
        page.onRequest(r -> {
            if (r.url().endsWith("/cancel")) {
                cancelRequests.add(r.method() + " " + r.url());
            }
        });

        page.navigate(Env.BASE_URL + "/orders/" + orderId);
        assertThat(page.getByTestId("notification-type"))
                .hasText("ORDER_CONFIRMED", new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));

        Compose.stop("inventory");
        try {
            page.getByTestId("cancel-order").click();
            Response accepted = page.waitForResponse(r -> r.url().endsWith("/api/orders/" + orderId + "/cancel"),
                    () -> page.getByTestId("cancel-order-confirm").click());
            assertThat(accepted.status()).as("cancel while Inventory is down").isEqualTo(202);

            assertThat(page.getByTestId("order-status")).hasText("CANCELLATION_PENDING");
            assertThat(page.getByTestId("order-title")).hasText("Cancellation in progress");
            assertThat(page.getByTestId("cancel-in-progress")).isVisible();
            assertThat(page.getByTestId("cancel-in-progress")).containsText("no need to cancel again");
            assertThat(page.getByTestId("cancel-section")).isHidden();
            assertThat(page.getByTestId("cancel-notification-pending")).isVisible();
            assertThat(page.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");

            // A reload while pending shows the same state.
            page.reload();
            assertThat(page.getByTestId("order-status")).hasText("CANCELLATION_PENDING");
            assertThat(page.getByTestId("cancel-in-progress")).isVisible();
            page.waitForTimeout(2_000);
            assertThat(page.getByTestId("order-status")).hasText("CANCELLATION_PENDING");
        } finally {
            Compose.startAndWaitNoDeps("inventory"); // Inventory comes back; the page is not touched.
        }

        // No click: the page notices completion and shows the cancellation notification.
        assertThat(page.getByTestId("order-status"))
                .hasText("CANCELLED", new LocatorAssertions.HasTextOptions().setTimeout(60_000));
        assertThat(page.getByTestId("cancel-in-progress")).isHidden();
        assertThat(page.getByTestId("cancel-notification-order-id"))
                .hasText(orderId, new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
        assertThat(page.getByTestId("cancel-notification-type")).hasText("ORDER_CANCELLED");
        assertThat(page.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");
        assertThat(cancelRequests).as("cancel requests sent by the page").hasSize(1);

        Map<String, Api.Stock> after = Api.stock();
        assertThat(after.get("HB-004")).as("HB-004 after recovery")
                .isEqualTo(new Api.Stock(before.get("HB-004").available() + 2, before.get("HB-004").reserved() - 2));
        assertThat(Api.notificationsFor(UUID.fromString(orderId), "ORDER_CANCELLED")).hasSize(1);
    }

    @Test
    @DisplayName("checkout: Standard is preselected; choosing Express shows Express on the order and in its confirmation")
    void expressDeliveryFromCheckoutToConfirmation() {
        addFromProductPage("DL-007", 1);
        page.navigate(Env.BASE_URL + "/checkout");
        assertThat(page.getByTestId("delivery-standard")).isChecked();
        assertThat(page.getByTestId("delivery-express")).not().isChecked();

        fillCheckout(Api.Contact.unique());
        page.getByTestId("delivery-express").check();
        Response placed = page.waitForResponse(r -> r.url().endsWith("/api/checkout"),
                () -> page.getByTestId("place-order").click());
        assertThat(placed.status()).isEqualTo(201);
        assertThat(json(placed.request().postData()).get("deliveryOption").asText()).as("sent by the page")
                .isEqualTo("EXPRESS");
        page.waitForURL(ORDER_URL);
        String orderId = orderIdFromUrl();

        assertThat(page.getByTestId("order-status")).hasText("CONFIRMED");
        assertThat(page.getByTestId("order-delivery-option")).hasText("Express");
        assertThat(page.getByTestId("notification-delivery-option"))
                .hasText("Express", new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
        assertThat(page.getByTestId("notification-message")).containsText("Delivery: Express");
        assertThat(page.getByTestId("notification-order-id")).hasText(orderId);
        assertThat(page.getByTestId("notification-type")).hasText("ORDER_CONFIRMED");

        page.reload();
        assertThat(page.getByTestId("order-delivery-option")).hasText("Express");
        assertThat(page.getByTestId("notification-delivery-option")).hasText("Express");
        assertThat(Api.get("/api/orders/" + orderId).body().get("deliveryOption").asText()).isEqualTo("EXPRESS");
        assertThat(Api.notificationsFor(UUID.fromString(orderId))).hasSize(1);
    }

    @Test
    @DisplayName("checkout without changing the choice places a Standard order")
    void standardDeliveryIsTheDefault() {
        addFromProductPage("HB-004", 1);
        page.navigate(Env.BASE_URL + "/checkout");
        fillCheckout(Api.Contact.unique());
        page.getByTestId("place-order").click();
        page.waitForURL(ORDER_URL);

        assertThat(page.getByTestId("order-delivery-option")).hasText("Standard");
        assertThat(page.getByTestId("notification-delivery-option"))
                .hasText("Standard", new LocatorAssertions.HasTextOptions().setTimeout(NOTIFICATION_TIMEOUT_MS));
        assertThat(Api.get("/api/orders/" + orderIdFromUrl()).body().get("deliveryOption").asText()).isEqualTo("STANDARD");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    void addFromProductPage(String sku, int quantity) {
        page.navigate(Env.BASE_URL + "/products/" + sku);
        assertThat(page.getByTestId("product-detail")).isVisible();
        page.getByTestId("qty-input").fill(String.valueOf(quantity));
        page.getByTestId("add-to-cart").click();
        assertThat(page.getByTestId("toast")).containsText("Added " + quantity + " ×");
    }

    void fillCheckout(Api.Contact c) {
        assertThat(page.getByTestId("checkout-form")).isVisible();
        page.getByTestId("field-name").fill(c.name());
        page.getByTestId("field-email").fill(c.email());
        page.getByTestId("field-line1").fill(c.line1());
        page.getByTestId("field-city").fill(c.city());
        page.getByTestId("field-postalCode").fill(c.postalCode());
        page.getByTestId("field-country").fill(c.country());
    }

    String orderIdFromUrl() {
        Matcher m = ORDER_URL.matcher(page.url());
        assertThat(m.matches()).as("order URL %s", page.url()).isTrue();
        return m.group(1);
    }

    @SuppressWarnings("unchecked")
    List<Map<String, Object>> storedCart() {
        Object raw = page.evaluate("localStorage.getItem('" + CART_KEY + "')");
        if (raw == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> items = Api.JSON.readValue((String) raw, List.class);
            return items.stream().map(m -> (Map<String, Object>) new LinkedHashMap<>(m)).toList();
        } catch (Exception e) {
            throw new AssertionError("cart storage is not JSON: " + raw, e);
        }
    }

    static JsonNode json(String text) {
        try {
            return Api.JSON.readTree(text);
        } catch (Exception e) {
            throw new AssertionError("not JSON: " + text, e);
        }
    }
}
