package ro.sellfluence.app;

import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;
import ro.sellfluence.db.ExchangeRateTable;
import ro.sellfluence.db.ExchangeRateTable.Rate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertificateFactory;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Imports the BNR rolling feed as RON per unit of the quoted currency. */
public final class ImportBnrExchangeRates {
    private static final URI FEED = URI.create("https://curs.bnr.ro/nbrfxrates10days.xml");
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final String BNR_ROOT_CA = "certsign-root-ca-g2.pem";
    private static final long MAX_RESPONSE_BYTES = 1_048_576;
    private static final long RESPONSE_TIMEOUT_SECONDS = 30;
    private static final Pattern CURRENCY_CODE = Pattern.compile("[A-Z]{3}");
    private static final Pattern DECIMAL = Pattern.compile("[+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)");

    private ImportBnrExchangeRates() {}

    public static void refresh(ExchangeRateTable table, Runnable checkpoint)
            throws IOException, InterruptedException, SQLException {
        checkpoint.run();
        var xml = download();
        checkpoint.run();
        var rates = parse(xml);
        checkpoint.run();
        table.upsertRates(rates);
    }

    private static byte[] download() throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(FEED).header("Accept", "application/xml, text/xml").build();
        try {
            return download(CLIENT, request);
        } catch (IOException failure) {
            if (!failedToBuildTrustPath(failure) || hasCustomTrustStore()) {
                throw failure;
            }
            try {
                return downloadWithBnrRoot(request);
            } catch (IOException fallbackFailure) {
                fallbackFailure.addSuppressed(failure);
                throw fallbackFailure;
            }
        }
    }

    private static byte[] downloadWithBnrRoot(HttpRequest request) throws IOException, InterruptedException {
        var sslParameters = new SSLParameters();
        sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
        var fallback = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslParameters(sslParameters)
                .sslContext(bnrSslContext())
                .build();
        try {
            return download(fallback, request);
        } finally {
            fallback.shutdownNow();
        }
    }

    private static byte[] download(HttpClient client, HttpRequest request) throws IOException, InterruptedException {
        var pending = client.sendAsync(request, BodyHandlers.limiting(BodyHandlers.ofByteArray(), MAX_RESPONSE_BYTES));
        try {
            var response = pending.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (response.statusCode() != 200) {
                throw new IOException("BNR exchange-rate feed returned HTTP " + response.statusCode());
            }
            return response.body();
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new HttpTimeoutException("Timed out downloading the BNR exchange-rate feed");
        } catch (InterruptedException e) {
            pending.cancel(true);
            Thread.currentThread().interrupt();
            throw e;
        } catch (ExecutionException e) {
            throw new IOException("Could not download the BNR exchange-rate feed", e.getCause());
        }
    }

    private static boolean failedToBuildTrustPath(IOException failure) {
        if (!(failure.getCause() instanceof SSLHandshakeException handshakeFailure)) {
            return false;
        }
        for (var cause = handshakeFailure.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof CertPathBuilderException) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCustomTrustStore() {
        return System.getProperty("javax.net.ssl.trustStore") != null
                || Files.isRegularFile(Path.of(System.getProperty("java.home"), "lib", "security", "jssecacerts"));
    }

    private static SSLContext bnrSslContext() throws IOException {
        // Public root from https://crl.certsign.ro/certsign-rootg2.crt, used only for the fixed BNR URL.
        try (var certificate = ImportBnrExchangeRates.class.getResourceAsStream(BNR_ROOT_CA)) {
            if (certificate == null) {
                throw new IOException("Missing bundled certSIGN ROOT CA G2 certificate for the BNR feed");
            }
            var trustStore = KeyStore.getInstance("PKCS12");
            trustStore.load(null, null);
            trustStore.setCertificateEntry("certsign-root-ca-g2",
                    CertificateFactory.getInstance("X.509").generateCertificate(certificate));
            var trustManagers = TrustManagerFactory.getInstance("PKIX");
            trustManagers.init(trustStore);
            var context = SSLContext.getInstance("TLS");
            context.init(null, trustManagers.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new IOException("Could not configure certSIGN ROOT CA G2 for the BNR feed", e);
        }
    }

    static List<Rate> parse(byte[] xml) throws IOException {
        var root = readRoot(xml);
        if (!"DataSet".equals(root.getLocalName())) {
            throw new IOException("Expected a BNR exchange-rate DataSet");
        }
        var body = requiredChild(root, "Body");
        if (!"RON".equals(requiredChild(body, "OrigCurrency").getTextContent().strip())) {
            throw new IOException("Expected RON as the BNR feed base currency");
        }

        var rates = new ArrayList<Rate>();
        var currenciesByDate = new HashMap<LocalDate, HashSet<String>>();
        for (var cube : children(body, "Cube")) {
            var date = parseDate(cube.getAttribute("date"));
            var dayRates = children(cube, "Rate");
            if (dayRates.isEmpty()) {
                throw new IOException("BNR feed contains no rates for " + date);
            }
            var currencies = currenciesByDate.computeIfAbsent(date, _ -> new HashSet<>());
            for (var element : dayRates) {
                var currency = element.getAttribute("currency");
                if (!CURRENCY_CODE.matcher(currency).matches()) {
                    throw new IOException("BNR feed contains an invalid currency code for " + date);
                }
                if (!currencies.add(currency)) {
                    throw new IOException("BNR feed contains duplicate rates for " + currency + " on " + date);
                }
                var rate = positiveDecimal(element.getTextContent(), "rate", date, currency);
                if (element.hasAttribute("multiplier")) {
                    var multiplier = positiveDecimal(element.getAttribute("multiplier"), "multiplier", date, currency);
                    rate = normalize(rate, multiplier);
                }
                rates.add(new Rate(date, currency, rate));
            }
        }
        if (rates.isEmpty()) {
            throw new IOException("BNR feed contains no exchange rates");
        }
        return List.copyOf(rates);
    }

    private static Element readRoot(byte[] xml) throws IOException {
        try {
            var factory = DocumentBuilderFactory.newDefaultNSInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler());
            return builder.parse(new ByteArrayInputStream(xml)).getDocumentElement();
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Could not parse the BNR exchange-rate XML", e);
        }
    }

    private static Element requiredChild(Element parent, String name) throws IOException {
        var elements = children(parent, name);
        if (elements.size() != 1) {
            throw new IOException("Expected one " + name + " element in the BNR feed");
        }
        return elements.getFirst();
    }

    private static List<Element> children(Element parent, String name) {
        var elements = new ArrayList<Element>();
        for (var child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && name.equals(element.getLocalName())
                    && Objects.equals(element.getNamespaceURI(), parent.getNamespaceURI())) {
                elements.add(element);
            }
        }
        return elements;
    }

    private static LocalDate parseDate(String value) throws IOException {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new IOException("BNR feed contains an invalid rate date", e);
        }
    }

    private static BigDecimal positiveDecimal(String value, String field, LocalDate date, String currency)
            throws IOException {
        var decimal = value.strip();
        if (DECIMAL.matcher(decimal).matches()) {
            var number = new BigDecimal(decimal);
            if (number.signum() > 0) {
                return number;
            }
        }
        throw new IOException("BNR feed contains an invalid " + field + " for " + currency + " on " + date);
    }

    private static BigDecimal normalize(BigDecimal rate, BigDecimal multiplier) {
        try {
            return rate.divide(multiplier);
        } catch (ArithmeticException e) {
            return rate.divide(multiplier, MathContext.DECIMAL128);
        }
    }
}
