package com.example.systemtests;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Captures README screenshots of the storefront journey at desktop and narrow widths into docs/screenshots.
 * Not a test of behaviour (that is BrowserSmokeTest); run with:  ./mvnw -f system-tests/pom.xml test -Pscreenshots
 */
@Tag("screenshots")
class StorefrontScreenshotsTest {

    static final Path OUT = Env.COMPOSE_DIR.resolve("docs").resolve("screenshots");

    @ParameterizedTest(name = "{0}")
    @CsvSource({"desktop, 1280, 860, 1", "mobile, 390, 844, 2"})
    void capture(String label, int width, int height, double scale) throws Exception {
        Files.createDirectories(OUT);
        Compose.loadDemoData();
        try (Playwright playwright = Playwright.create();
             Browser browser = playwright.chromium().launch(BrowserSmokeTest.launchOptions())) {
            PlaywrightAssertions.setDefaultAssertionTimeout(10_000);
            BrowserContext context = browser.newContext(new Browser.NewContextOptions()
                    .setViewportSize(width, height).setDeviceScaleFactor(scale)
                    .setIsMobile("mobile".equals(label)).setHasTouch("mobile".equals(label)));
            Page page = context.newPage();

            page.navigate(Env.BASE_URL + "/");
            assertThat(page.getByTestId("product-card-KB-001")).isVisible();
            shot(page, label, "1-catalog");

            page.navigate(Env.BASE_URL + "/products/KB-001");
            assertThat(page.getByTestId("product-name")).isVisible();
            page.getByTestId("qty-input").fill("2");
            page.getByTestId("add-to-cart").click();
            assertThat(page.getByTestId("toast")).isVisible();
            shot(page, label, "2-product");

            page.navigate(Env.BASE_URL + "/products/CB-005");
            page.getByTestId("qty-input").fill("3");
            page.getByTestId("add-to-cart").click();
            page.navigate(Env.BASE_URL + "/cart");
            assertThat(page.getByTestId("cart-line-CB-005")).isVisible();
            shot(page, label, "3-cart");

            // Stock changes after the items were added: another customer buys one cable organizer.
            Api.checkout(Map.of("CB-005", 1), Api.Contact.unique());
            page.navigate(Env.BASE_URL + "/checkout");
            Api.Contact c = new Api.Contact("Ada Lovelace", "ada@example.com", "1 Analytical Way", "London", "NW1 6XE", "United Kingdom");
            page.getByTestId("field-name").fill(c.name());
            page.getByTestId("field-email").fill("ada@example");
            page.getByTestId("place-order").click();
            assertThat(page.getByTestId("error-email")).isVisible();
            shot(page, label, "4-checkout-validation");

            page.getByTestId("field-email").fill(c.email());
            page.getByTestId("field-line1").fill(c.line1());
            page.getByTestId("field-city").fill(c.city());
            page.getByTestId("field-postalCode").fill(c.postalCode());
            page.getByTestId("field-country").fill(c.country());
            page.getByTestId("place-order").click();
            assertThat(page.getByTestId("checkout-shortages")).isVisible();
            shot(page, label, "5-checkout-insufficient-stock");

            page.getByTestId("back-to-cart").click();
            page.getByTestId("cart-fix-CB-005").click();
            assertThat(page.getByTestId("cart-qty-CB-005")).hasValue("2");
            shot(page, label, "6-cart-corrected");

            Compose.stop("notifications");
            try {
                page.getByTestId("go-to-checkout").click();
                page.getByTestId("field-name").fill(c.name());
                page.getByTestId("field-email").fill(c.email());
                page.getByTestId("field-line1").fill(c.line1());
                page.getByTestId("field-city").fill(c.city());
                page.getByTestId("field-postalCode").fill(c.postalCode());
                page.getByTestId("field-country").fill(c.country());
                page.getByTestId("place-order").click();
                assertThat(page.getByTestId("notification-pending")).isVisible();
                shot(page, label, "7-order-pending-notification");
            } finally {
                Compose.startAndWait("notifications");
            }
            assertThat(page.getByTestId("notification")).isVisible(
                    new LocatorAssertions.IsVisibleOptions().setTimeout(Env.ASYNC_TIMEOUT.toMillis()));
            shot(page, label, "8-order-confirmed");

            page.navigate(Env.BASE_URL + "/cart");
            assertThat(page.getByTestId("cart-empty")).isVisible();
            shot(page, label, "9-cart-empty");
            context.close();
        }
    }

    private static void shot(Page page, String label, String name) {
        // Full-page captures taken while scrolled would paint the sticky header mid-page.
        page.evaluate("window.scrollTo(0, 0)");
        page.screenshot(new Page.ScreenshotOptions().setPath(OUT.resolve(label + "-" + name + ".png")).setFullPage(true));
    }
}
