package ro.sellfluence.app;

import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import ro.sellfluence.db.PassKey;
import ro.sellfluence.db.StockCategoryShipments;
import ro.sellfluence.db.StockCategoryTable;
import ro.sellfluence.db.StockImportTable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.json.JsonMapper;

import java.sql.SQLException;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Employee web API, covered by Server's /app/* authentication. */
final class StockCategoryRoutes {
    private StockCategoryRoutes() {}
    private static final Logger LOG = Logger.getLogger(StockCategoryRoutes.class.getName());
    private static final String CATEGORY = "/app/stocuri/{group}/categories/{id}";
    private static final JsonMapper JSON = JsonMapper.builder()
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    static void register(JavalinDefaultRoutingApi app, StockCategoryTable table) {
        app.get("/app/stocuri/categories", ctx -> respond(ctx, table::list));
        app.get("/app/stocuri/{group}/centralizator", ctx -> respond(ctx, () -> table.centralizer(ctx.pathParam("group"))));
        app.get(CATEGORY, ctx -> respond(ctx, () -> table.report(ctx.pathParam("group"), id(ctx),
                ctx.queryParam("from"), ctx.queryParam("to"))));
        app.put(CATEGORY + "/sales-correction", ctx -> edit(ctx, StockCategoryTable.SalesCorrection.class, table::correctSales));
        app.put(CATEGORY + "/sales-forecast", ctx -> edit(ctx, StockCategoryTable.SalesForecast.class, table::setSalesForecast));
        app.put(CATEGORY + "/closing-stock", ctx -> edit(ctx, StockCategoryTable.ClosingStockEdit.class, table::editClosingStock));
        app.put(CATEGORY + "/planned-imports", ctx -> edit(ctx, StockCategoryTable.ImportPlan.class, table::planImports));
        app.get(CATEGORY + "/shipments/options", ctx -> respond(ctx, () -> table.shipments().options(
                ctx.pathParam("group"), id(ctx), ctx.queryParam("pnk"), ctx.queryParam("month"))));
        app.post(CATEGORY + "/shipments", ctx -> employeeWrite(ctx, StockCategoryTable.ShipmentRequest.class, table::createShipment));
        app.post(CATEGORY + "/shipments/remove", ctx -> employeeWrite(ctx, StockCategoryShipments.Removal.class, table.shipments()::remove));
    }

    @FunctionalInterface
    private interface Write<T, R> {
        R save(String group, int id, T body, String actor) throws SQLException;
    }

    private static <T> void edit(Context ctx, Class<T> type, Write<T, Long> action) {
        employeeWrite(ctx, type, (group, id, body, actor) -> Map.of("revision", action.save(group, id, body, actor)));
    }

    private static <T> void employeeWrite(Context ctx, Class<T> type, Write<T, ?> action) {
        Object user = ctx.sessionAttribute("user");
        if (!(user instanceof PassKey.User employee)
                || (employee.role() != PassKey.Role.user && employee.role() != PassKey.Role.admin)) {
            ctx.header("Cache-Control", "no-store").status(403).json(Map.of("error", "Este necesar un cont de angajat."));
            return;
        }
        respond(ctx, () -> {
            var contentType = ctx.contentType();
            if (contentType == null || !contentType.split(";", 2)[0].strip().equalsIgnoreCase("application/json"))
                throw new IllegalArgumentException("Trimiteți valorile în format JSON.");
            T input;
            try {
                input = JSON.readValue(ctx.body(), type);
            } catch (JacksonException invalid) {
                throw new IllegalArgumentException("Valorile trimise nu au un format valid.");
            }
            return action.save(ctx.pathParam("group"), id(ctx), input, employee.username());
        });
    }

    private static int id(Context ctx) {
        try {
            return Integer.parseInt(ctx.pathParam("id"));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Identificator de categorie invalid.");
        }
    }

    @FunctionalInterface
    private interface Action {
        Object run() throws SQLException;
    }

    private static void respond(Context ctx, Action action) {
        ctx.header("Cache-Control", "no-store");
        try {
            ctx.contentType("application/json").result(JSON.writeValueAsString(action.run()));
        } catch (StockCategoryTable.NotFound missing) {
            ctx.status(404).json(Map.of("error", "Categoria sau produsul nu a fost găsit."));
        } catch (StockImportTable.NotFound missing) {
            ctx.status(404).json(Map.of("error", missing.getMessage()));
        } catch (StockCategoryTable.Conflict conflict) {
            ctx.status(409).json(Map.of("error", "Valoarea a fost modificată între timp. Reîncarcă datele."));
        } catch (StockImportTable.Conflict conflict) {
            ctx.status(409).json(Map.of("error", conflict.getMessage()));
        } catch (IllegalArgumentException invalid) {
            ctx.status(400).json(Map.of("error", invalid.getMessage()));
        } catch (SQLException error) {
            LOG.log(Level.SEVERE, "Database failure for stock categories", error);
            ctx.status(500).json(Map.of("error", "Eroare la accesarea categoriilor de stocuri."));
        }
    }
}
