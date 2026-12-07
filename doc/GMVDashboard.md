# GMV Dashboard

**GMV (incl. VAT)** shows daily sales in RON by selling company. Select a month and either one company or **All companies**. **Calculate GMV** reads the orders again. The current month runs through today in Europe/Bucharest. Use **Orders, Returns & GMV** for a single product, contributing order lines and CSV.

| Field | How it is calculated |
| --- | --- |
| Gross unit price | Net line price × (1 + line VAT rate), rounded to two decimals using half-even rounding. |
| Line contribution | Gross unit price × signed quantity + the signed seller-funded voucher adjustment, including its VAT. Shipping and eMAG-funded vouchers are excluded from this adjustment. |
| Daily company GMV | Sum of the month's contributions on each source order date, grouped by the selling account's company. A company with no recorded sales on an elapsed day has zero GMV. |
| Monthly GMV | Sum of daily GMV for the selected companies. Future days have no observation. Missing or unsupported currency prevents a RON total. |

**How storno changes the chart.** If the finalized and storno snapshots are both inside the month, the remaining quantity is valued at the storno price on the storno snapshot's order date. Four units at 100 RON followed by three remaining at 110 RON give **330 RON**, assuming gross prices and no seller voucher. If only one snapshot falls in the period, its contribution uses the matched state to work out the sale or reversal. Finalized return requests do not create an additional deduction.

Product Performance has a separate **Total Sales (excl. VAT)** metric based on dated sale events. [Product Performance](ProductPerformance.md)

**Implementation** · [GMV rules](../src/main/java/ro/sellfluence/db/GMV.java) · [Dashboard aggregation](../src/main/java/ro/sellfluence/db/GMVDashboardTable.java)
