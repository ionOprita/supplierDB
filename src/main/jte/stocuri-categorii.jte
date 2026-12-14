@param String userName
@param String userRole
@param String pageTitle

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section id="stockCategories" lang="ro" aria-labelledby="title">
        <div class="sc-controls">
            <label for="scGroup">Grup de firme
                <select id="scGroup" disabled></select>
            </label>
            <label for="scCategory">Categorie
                <select id="scCategory" disabled></select>
            </label>
            <fieldset class="sc-period" aria-label="Perioadă">
                <label for="scFrom">De la
                    <input type="month" id="scFrom" required disabled>
                </label>
                <label for="scTo">Până la
                    <input type="month" id="scTo" required disabled>
                </label>
            </fieldset>
        </div>
        <div id="scNotice" role="status" aria-live="polite"></div>
        <p id="scShipmentConfirmation" role="status" aria-live="polite"></p>
        <button id="scRetry" type="button" hidden>Reîncearcă</button>
        <section id="scReport" hidden aria-labelledby="scHeading">
            <h2 id="scHeading"></h2>
            <ul class="sc-legend" aria-label="Legenda culorilor">
                <li class="sc-legend-import">Intrare din import</li>
                <li class="sc-legend-low" id="scLowStock">Stoc redus</li>
                <li class="sc-legend-depleted">Stoc zero sau negativ</li>
            </ul>
            @template.stockForecastLegend(id = "scForecastLegend")
            <p id="scCoverage" hidden></p>
            <div id="scProducts"></div>
        </section>
        <dialog id="scActionsDialog" aria-labelledby="scActionsTitle">
            <h2 id="scActionsTitle"></h2>
            <p id="scActionDetails"></p>
            <div class="sc-month-actions">
                <button id="scActionClosing" type="button">Modifică stocul final</button>
                <button id="scActionForecast" type="button">Modifică vânzările estimate</button>
                <button id="scActionCorrection" type="button">Ajustează vânzările</button>
                <button id="scActionShipment" type="button">Adaugă import</button>
            </div>
            <button id="scActionsCancel" type="button">Închide</button>
        </dialog>
        <dialog id="scClosingDialog" aria-labelledby="scClosingTitle">
            <form id="scClosingForm">
                <h2 id="scClosingTitle">Modifică stocul final</h2>
                <p id="scClosingContext"></p>
                <label for="scClosingQty">Stoc final (buc.)</label>
                <input id="scClosingQty" type="number" step="1" required aria-describedby="scClosingHelp">
                <small id="scClosingHelp">Introdu noul stoc în bucăți întregi. Importurile și vânzările ulterioare vor modifica această valoare.</small>
                <p id="scClosingMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scClosingSave" type="submit" class="primary-action">Salvează</button>
                    <button id="scClosingCancel" type="button">Închide</button>
                    <button id="scClosingReset" type="button" hidden>Anulează ajustarea stocului</button>
                    <button id="scClosingReload" type="button" hidden>Reîncarcă stocul actual</button>
                </div>
            </form>
        </dialog>
        <dialog id="scForecastDialog" aria-labelledby="scForecastTitle">
            <form id="scForecastForm">
                <h2 id="scForecastTitle">Ajustează vânzările estimate</h2>
                <p id="scForecastContext"></p>
                <label for="scForecastQty">Estimare lunară (buc.)</label>
                <input id="scForecastQty" type="number" step="1" min="0" required inputmode="numeric">
                <p id="scForecastMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scForecastSave" type="submit" class="primary-action">Salvează</button>
                    <button id="scForecastCancel" type="button">Închide</button>
                    <button id="scForecastReset" type="button" hidden>Revino la estimarea automată</button>
                    <button id="scForecastReload" type="button" hidden>Reîncarcă valoarea salvată</button>
                </div>
            </form>
        </dialog>
        <dialog id="scCorrectionDialog" aria-labelledby="scCorrectionTitle">
            <form id="scCorrectionForm">
                <h2 id="scCorrectionTitle">Ajustează</h2>
                <p id="scCorrectionContext"></p>
                <label for="scCorrectionOperation">Cum vrei să ajustezi vânzările?</label>
                <select id="scCorrectionOperation">
                    <option value="set">Setează totalul vândut</option>
                    <option value="adjust">Ajustează vânzările cu +/−</option>
                </select>
                <label for="scCorrectionQty" id="scCorrectionLabel">Total vândut în lună (buc.)</label>
                <input id="scCorrectionQty" type="number" step="1" required aria-describedby="scCorrectionHelp scCorrectionPreview">
                <small id="scCorrectionHelp"></small>
                <p id="scCorrectionPreview" aria-live="polite"></p>
                <p id="scCorrectionMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scCorrectionSave" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scCorrectionCancel">Închide</button>
                    <button type="button" id="scCorrectionReset" hidden>Șterge toate corectările de vânzări</button>
                    <button type="button" id="scCorrectionReload" hidden>Reîncarcă valorile salvate</button>
                </div>
            </form>
        </dialog>
        <dialog id="scShipmentDialog" aria-labelledby="scShipmentTitle">
            <form id="scShipmentForm">
                <h2 id="scShipmentTitle">Adaugă import</h2>
                <p id="scShipmentContext"></p>
                <label for="scShipmentDossier">Dosar de import</label>
                <select id="scShipmentDossier" required></select>
                <label for="scShipmentReference" id="scShipmentRefLabel" hidden>Referință import nou</label>
                <input id="scShipmentReference" type="text" placeholder="Automat" autocomplete="off" hidden>
                <label for="scShipmentQty">Cantitate în acest transport (buc.)</label>
                <input id="scShipmentQty" type="number" step="1" min="1" required inputmode="numeric">
                <p id="scShipmentMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scShipmentSave" type="submit" class="primary-action">Salvează</button>
                    <button id="scShipmentReload" type="button" hidden>Reîncarcă</button>
                    <button id="scShipmentCancel" type="button">Închide</button>
                </div>
            </form>
        </dialog>
        <dialog id="scDeleteDialog" aria-labelledby="scDeleteTitle">
            <form id="scDeleteForm">
                <h2 id="scDeleteTitle">Șterge import</h2>
                <p id="scDeleteContext"></p>
                <label id="scDeleteSourceLabel" for="scDeleteSource">Import de șters</label>
                <select id="scDeleteSource" required></select>
                <p id="scDeleteHelp"></p>
                <p id="scDeleteMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scDeleteSave" type="submit">Șterge import</button>
                    <button id="scDeleteReload" type="button" hidden>Reîncarcă</button>
                    <button id="scDeleteCancel" type="button">Renunță</button>
                </div>
            </form>
        </dialog>
        <dialog id="scImportDialog" aria-labelledby="scImportTitle">
            <form id="scImportForm">
                <h2 id="scImportTitle">Modifică importul</h2>
                <p id="scImportContext"></p>
                <label for="scImportQty">Cantitate import (buc.)</label>
                <input id="scImportQty" type="number" step="1" min="0" required aria-describedby="scImportSource">
                <small id="scImportSource"></small>
                <p id="scImportMessage" role="status" aria-live="polite"></p>
                <div class="sc-dialog-actions">
                    <button id="scImportSave" type="submit" class="primary-action">Salvează</button>
                    <button type="button" id="scImportCancel">Închide</button>
                    <button type="button" id="scImportReset" hidden>Revino la cantitatea din foaie</button>
                    <button type="button" id="scImportReload" hidden>Reîncarcă valorile salvate</button>
                </div>
            </form>
        </dialog>
        <noscript>Activează JavaScript pentru a vedea stocurile pe categorii.</noscript>
    </section>
    <script type="module" src="/js/stocuri-categorii.js"></script>
`)
