# Rolling Return Rate

For each product and calendar day, the chart follows the units sold in the preceding 90 days **including that day**. A return starts counting on its return date and leaves the numerator when its original sale leaves the window. The series runs from the first to the last qualifying event.

| Field | Formula or source |
| --- | --- |
| Sold units (`sold_qty`) | Sum of original line quantities (`initial_qty`) for sales still in the window. Orders are scoped by seller and order ID, using the canonical snapshot and statuses 4 or 5. |
| Returned units (`returned_qty`) | Sum of finalized RMA quantities (status 7) linked to those sale lines by order and product identifiers. The return must fall within both the configured delay and the sale window. With the current settings the last eligible date is sale date + 89 days. |
| Raw rate | Returned units ÷ sold units. Blank when sold units are zero. |
| Baseline (`p0`) | Sum of the daily rolling returned quantities ÷ sum of the daily rolling sold quantities over the entire series. Zero when the denominator is zero. |
| Smoothed rate | `(returned units + 100 × p0) / (sold units + 100)`. The 100-unit weight pulls low-volume days toward the product baseline. |
| Reliable | True from 20 sold units in the window. |

For example, 5 returns from 50 units give a raw rate of 10%. With a 4% baseline, the smoothed rate is `(5 + 100 × 0.04) / (50 + 100) = 6%`.

The eMAG import refreshes the materialized views in dependency order: `orders_canonical` → `sales_daily` → `returns_linked`. The chart reads the refreshed views. The Profit Calculator's returns and refusals use a different time window and denominator. [View definitions](../src/main/java/ro/sellfluence/db/versions/EmagMirrorDBVersion31.java) · [Rolling query](../src/main/java/ro/sellfluence/db/EmagMirrorDB.java) · [Chart parameters](../src/main/java/ro/sellfluence/api/API.java) · [Profit Calculator](ProfitCalculator.md)
