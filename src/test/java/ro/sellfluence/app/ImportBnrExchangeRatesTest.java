package ro.sellfluence.app;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ro.sellfluence.db.ExchangeRateTable.Rate;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ImportBnrExchangeRatesTest {
    @Test
    void parsesAllDatesAndNormalizesRatesPerUnit() throws IOException {
        var rates = parse(dataset("""
                <Cube date="2026-12-17">
                    <Rate currency="EUR">5.3490</Rate>
                    <Rate currency="HUF" multiplier="100">1.4614</Rate>
                </Cube>
                <Cube date="2026-12-18">
                    <Rate currency="EUR">5.3500</Rate>
                    <Rate currency="IDR" multiplier="100">0.0283</Rate>
                </Cube>
                """));

        assertEquals(List.of(
                new Rate(LocalDate.of(2026, 12, 17), "EUR", new BigDecimal("5.3490")),
                new Rate(LocalDate.of(2026, 12, 17), "HUF", new BigDecimal("0.014614")),
                new Rate(LocalDate.of(2026, 12, 18), "EUR", new BigDecimal("5.3500")),
                new Rate(LocalDate.of(2026, 12, 18), "IDR", new BigDecimal("0.000283"))
        ), rates);
    }

    @Test
    void acceptsPrefixedBnrElements() throws IOException {
        assertEquals(List.of(new Rate(LocalDate.of(2026, 12, 17), "EUR", new BigDecimal("5.3490"))), parse("""
                <bnr:DataSet xmlns:bnr="http://www.bnr.ro/xsd">
                    <bnr:Body>
                        <bnr:OrigCurrency>RON</bnr:OrigCurrency>
                        <bnr:Cube date="2026-12-17">
                            <bnr:Rate currency="EUR">5.3490</bnr:Rate>
                        </bnr:Cube>
                    </bnr:Body>
                </bnr:DataSet>
                """));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<Rate currency=\"HUF\" multiplier=\"0\">1.4614</Rate>",
            "<Rate currency=\"HUF\" multiplier=\"\">1.4614</Rate>",
            "<Rate currency=\"HUF\">-1.4614</Rate>",
            "<Rate currency=\"HUF\">invalid</Rate>",
            "<Rate currency=\"HU\">1.4614</Rate>",
            "<Rate currency=\"EUR\">5.3500</Rate>"
    })
    void rejectsTheWholeFeedIfARateIsInvalidOrDuplicated(String invalidRate) {
        var xml = dataset("""
                <Cube date="2026-12-17">
                    <Rate currency="EUR">5.3490</Rate>
                    %s
                </Cube>
                """.formatted(invalidRate));

        assertThrows(IOException.class, () -> parse(xml));
    }

    @Test
    void rejectsMissingRatesMalformedXmlAndWrongBaseCurrency() {
        var xml = dataset("""
                <Cube date="2026-12-17"><Rate currency="EUR">5.3490</Rate></Cube>
                """);

        assertThrows(IOException.class, () -> parse(dataset("")));
        assertThrows(IOException.class, () -> parse(dataset("<Cube date=\"2026-12-17\"/>")));
        assertThrows(IOException.class, () -> parse(xml.replace("2026-12-17", "2026-02-30")));
        assertThrows(IOException.class, () -> parse(xml.replace("</DataSet>", "")));
        assertThrows(IOException.class, () -> parse(xml.replace(">RON<", ">USD<")));
    }

    @Test
    void rejectsDoctypeDeclarations() {
        var xml = "<!DOCTYPE DataSet [<!ENTITY rate '5.3490'>]>" + dataset("""
                <Cube date="2026-12-17"><Rate currency="EUR">&rate;</Rate></Cube>
                """);

        assertThrows(IOException.class, () -> parse(xml));
    }

    private static String dataset(String cubes) {
        return """
                <DataSet xmlns="https://www.bnr.ro/xsd">
                    <Header><Publisher>National Bank of Romania</Publisher></Header>
                    <Body>
                        <Subject>Reference rates</Subject>
                        <OrigCurrency>RON</OrigCurrency>
                        %s
                    </Body>
                </DataSet>
                """.formatted(cubes);
    }

    private static List<Rate> parse(String xml) throws IOException {
        return ImportBnrExchangeRates.parse(xml.getBytes(UTF_8));
    }
}
