@import java.math.RoundingMode
@import java.net.URLEncoder
@import java.nio.charset.StandardCharsets
@import java.text.NumberFormat
@import java.util.List
@import java.util.Locale
@import java.util.Map
@import ro.sellfluence.db.MikiReports.Report
@import ro.sellfluence.db.MikiReports.WorkbookOption

@param String userName
@param String userRole
@param String pageTitle
@param List<WorkbookOption> workbooks
@param String query
@param String productQuery
@param Report report
@param String errorMessage
@param Map<Integer, String> sheetLinks
@param String previousPageUrl
@param String nextPageUrl

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section id="rapoarteMiki" lang="ro" aria-labelledby="title">
        <div class="miki-catalog" data-miki-search>
            <label class="miki-catalog-label" for="mikiReportSearch">Caută un raport
                <input type="search" id="mikiReportSearch" name="q" autocomplete="off"
                       value="${report == null ? query : ""}" placeholder="Nume sau număr de categorie">
            </label>
            <div class="miki-search-panel">
                <div id="mikiSearchResults" class="miki-search-results">
                    @for(var workbook : workbooks)
                        <a id="mikiReportOption-${workbook.fileId()}"
                           href="/private/rapoarte-miki?file=${URLEncoder.encode(workbook.fileId(), StandardCharsets.UTF_8)}"
                           data-miki-result data-miki-title="${workbook.title()}"
                           aria-current="${report != null && workbook.fileId().equals(report.workbook().fileId()) ? "page" : null}">
                            <span class="miki-result-title">${workbook.title()}</span>
                            <span class="miki-result-folder">${workbook.folderPath()}</span>
                        </a>
                    @endfor
                </div>
                <p class="miki-search-status" data-miki-search-status role="status" hidden></p>
            </div>
        </div>

        @if(errorMessage != null)
            <p class="miki-error" role="alert">${errorMessage}</p>
        @elseif(workbooks.isEmpty() && report == null)
            <p role="status">Nu există rapoarte importate.</p>
        @elseif(report == null)
            <p>Alege un raport pentru a vedea vânzările lunare.</p>
        @endif

        @if(report != null)
            <section class="miki-report" aria-labelledby="mikiReportTitle">
                <header class="miki-report-header">
                    <div>
                        <h2 id="mikiReportTitle">${report.workbook().title()}</h2>
                        <p>${report.workbook().folderPath()}</p>
                    </div>
                    @if(report.sourceUrl() != null)
                        <a href="${report.sourceUrl()}" target="_blank" rel="noopener noreferrer">Foaia originală</a>
                    @endif
                </header>

                <div class="miki-report-controls">
                    <nav class="miki-sheets" aria-label="Foi de statistici">
                        @for(var sheet : report.sheets())
                            @if(sheet.sourceSheetId() == report.selectedSheet().sourceSheetId())
                                <a href="${sheetLinks.get(sheet.sourceSheetId())}" aria-current="page">${sheet.title()}</a>
                            @else
                                <a href="${sheetLinks.get(sheet.sourceSheetId())}">${sheet.title()}</a>
                            @endif
                        @endfor
                    </nav>
                    <form class="miki-controls miki-view-controls" action="/private/rapoarte-miki" method="get">
                        <input type="hidden" name="q" value="${query}">
                        <input type="hidden" name="file" value="${report.workbook().fileId()}">
                        <input type="hidden" name="sheet" value="${report.selectedSheet().sourceSheetId()}">
                        @if(!report.availableYears().isEmpty())
                            <label for="mikiYear">An
                                <select id="mikiYear" name="year">
                                    <option value="">Toți anii</option>
                                    @for(var year : report.availableYears())
                                        @if(year.equals(report.selectedYear()))
                                            <option value="${year}" selected>${year}</option>
                                        @else
                                            <option value="${year}">${year}</option>
                                        @endif
                                    @endfor
                                </select>
                            </label>
                        @endif
                        <label for="mikiProduct">Produs sau PNK
                            <input type="search" id="mikiProduct" name="product" value="${productQuery}">
                        </label>
                        <button type="submit">Aplică</button>
                    </form>
                </div>

                @if(report.columns().isEmpty())
                    <p class="miki-empty" role="status">Foaia nu conține vânzări lunare raportate.</p>
                @endif

                @if(!report.columns().isEmpty() || !report.products().isEmpty())
                    !{
                        var numberFormat = NumberFormat.getNumberInstance(Locale.forLanguageTag("ro-RO"));
                        numberFormat.setMaximumFractionDigits(2);
                        numberFormat.setRoundingMode(RoundingMode.HALF_UP);
                    }
                    <div class="miki-table-notes" id="mikiTableNotes">
                        <span>${report.totalProducts()} produse găsite</span>
                        <span>— Date indisponibile</span>
                        @if(!report.products().isEmpty())
                            <span>Indicatori pe produs pentru întreaga foaie</span>
                        @endif
                        @if(!report.columns().isEmpty())
                            <span>Parțial indică totalul lunilor raportate</span>
                        @endif
                    </div>
                    <div class="miki-table-wrap" role="region" aria-label="Indicatori pe produs și vânzări lunare" tabindex="0">
                        <table aria-describedby="mikiTableNotes">
                            <colgroup span="3"></colgroup>
                            <colgroup span="4"></colgroup>
                            @for(var year : report.availableYears())
                                @if(report.selectedYear() == null || year.equals(report.selectedYear()))
                                    <colgroup span="17"></colgroup>
                                @endif
                            @endfor
                            <thead>
                                <tr>
                                    <th class="miki-link-col" scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}">Link</th>
                                    <th class="miki-product-col" scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}">Nume produs</th>
                                    <th class="miki-pnk-col" scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}">PNK</th>
                                    <th scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}">Preț mediu</th>
                                    <th scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}"
                                        title="Estimare din Unit. / Order pentru valori între 0 și 1">Rată estimată de retur</th>
                                    <th scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}">GMV / lună</th>
                                    <th scope="col" rowspan="${report.columns().isEmpty() ? 1 : 2}"
                                        title="Estimare la 10% din GMV / lună">Profit 10%</th>
                                    @for(var year : report.availableYears())
                                        @if(report.selectedYear() == null || year.equals(report.selectedYear()))
                                            <th class="miki-year-heading" scope="colgroup" colspan="17">${year}</th>
                                        @endif
                                    @endfor
                                </tr>
                                @if(!report.columns().isEmpty())
                                    <tr>
                                        @for(var column : report.columns())
                                            <th scope="col" data-period="${column.kind()}">${column.label()}</th>
                                        @endfor
                                    </tr>
                                @endif
                            </thead>
                            @if(!report.columns().isEmpty())
                                <tbody class="miki-summary">
                                    <tr>
                                        <td class="miki-link-col"></td>
                                        <th class="miki-product-col" scope="row" title="Totaluri lunare publicate în raport">Total categorie</th>
                                        <td class="miki-pnk-col"></td>
                                        <td colspan="4"></td>
                                        @for(int i = 0; i < report.columns().size(); i++)
                                            <td data-period="${report.columns().get(i).kind()}" data-missing="${report.categoryTotals().get(i).units() == null}">
                                                ${report.categoryTotals().get(i).units() == null ? "—" : report.categoryTotals().get(i).units().toString()}
                                                @if(report.categoryTotals().get(i).partial())
                                                    <small class="miki-partial">Parțial</small>
                                                @endif
                                            </td>
                                        @endfor
                                    </tr>
                                    <tr>
                                        <td class="miki-link-col"></td>
                                        <th class="miki-product-col" scope="row">Variație față de luna precedentă</th>
                                        <td class="miki-pnk-col"></td>
                                        <td colspan="4"></td>
                                        @for(var cell : report.categoryTotals())
                                            <td data-missing="${cell.growthPercent() == null}">
                                                ${cell.growthPercent() == null ? "—" : cell.growthPercent().toPlainString().replace('.', ',') + "%"}
                                            </td>
                                        @endfor
                                    </tr>
                                </tbody>
                            @endif
                            <tbody>
                                @for(var product : report.products())
                                    !{
                                        var returnPercent = product.returnPercent();
                                        var monthlyProfit = product.monthlyProfit();
                                    }
                                    <tr>
                                        <td class="miki-link-col">
                                            @if(product.link() != null)
                                                <a href="${product.link()}" target="_blank" rel="noopener noreferrer" aria-label="Produsul ${product.pnk()} pe eMAG">eMAG</a>
                                            @else
                                                <span class="miki-missing">—</span>
                                            @endif
                                        </td>
                                        <th class="miki-product-col" scope="row">${product.name() == null || product.name().isBlank() ? "—" : product.name()}</th>
                                        <td class="miki-pnk-col">${product.pnk()}</td>
                                        <td data-missing="${product.averagePrice() == null}">${product.averagePrice() == null ? "—" : numberFormat.format(product.averagePrice())}</td>
                                        <td data-missing="${returnPercent == null}">${returnPercent == null ? "—" : numberFormat.format(returnPercent) + "%"}</td>
                                        <td data-missing="${product.monthlyGmv() == null}">${product.monthlyGmv() == null ? "—" : numberFormat.format(product.monthlyGmv())}</td>
                                        <td data-missing="${monthlyProfit == null}">${monthlyProfit == null ? "—" : numberFormat.format(monthlyProfit)}</td>
                                        @for(int i = 0; i < report.columns().size(); i++)
                                            <td data-period="${report.columns().get(i).kind()}" data-missing="${product.cells().get(i).units() == null}">
                                                ${product.cells().get(i).units() == null ? "—" : product.cells().get(i).units().toString()}
                                                @if(product.cells().get(i).partial())
                                                    <small class="miki-partial">Parțial</small>
                                                @endif
                                            </td>
                                        @endfor
                                    </tr>
                                @endfor
                            </tbody>
                        </table>
                    </div>
                @endif

                @if(report.products().isEmpty())
                    <p class="miki-empty" role="status">Nu au fost găsite produse.</p>
                @endif

                @if(previousPageUrl != null || nextPageUrl != null)
                    <nav class="miki-pagination" aria-label="Pagini de produse">
                        @if(previousPageUrl != null)
                            <a href="${previousPageUrl}" rel="prev">Înapoi</a>
                        @endif
                        <span>Pagina ${report.page()} din ${report.totalPages()}</span>
                        @if(nextPageUrl != null)
                            <a href="${nextPageUrl}" rel="next">Înainte</a>
                        @endif
                    </nav>
                @endif
            </section>
        @endif
    </section>
    <script type="module" src="/js/rapoarte-miki.js"></script>
`)
