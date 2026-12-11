@import ro.sellfluence.db.MarketReportsTable.Diagnostics
@param String userName
@param String userRole
@param String pageTitle
@param int page
@param Diagnostics report

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, content = @`
    <section lang="ro">
        <a href="/private/tasks">Înapoi la taskuri</a>
        <p>${report.counts().workbooks()} registre · ${report.counts().months()} luni de piață · ${report.counts().productMonths()} luni de produs</p>
        <p>${report.counts().warnings()} avertismente · ${report.counts().overlaps()} diferențe între registre</p>
        @if(!report.issues().isEmpty())
            <div class="wrap">
                <table class="task-history-table">
                    <thead><tr><th scope="col">Observație</th><th scope="col">Sursă</th><th scope="col">Sursă comparată</th></tr></thead>
                    <tbody>
                    @for(var issue : report.issues())
                        <tr>
                            <td>${issue.message()}</td>
                            <td><a href="https://docs.google.com/spreadsheets/d/${issue.fileId()}/edit#gid=${issue.sheetId()}${issue.cell() == null ? "" : "&range=" + issue.cell()}">${issue.fileName()}${issue.cell() == null ? "" : " · " + issue.cell()}</a></td>
                            <td>
                                @if(issue.otherFileId() != null)
                                    <a href="https://docs.google.com/spreadsheets/d/${issue.otherFileId()}/edit#gid=${issue.otherSheetId()}${issue.otherCell() == null ? "" : "&range=" + issue.otherCell()}">${issue.otherFileName()}${issue.otherCell() == null ? "" : " · " + issue.otherCell()}</a>
                                @endif
                            </td>
                        </tr>
                    @endfor
                    </tbody>
                </table>
            </div>
        @endif
        @if(page > 1 || report.more())
            <nav class="page-actions" aria-label="Pagini de rezultate">
                @if(page > 1)
                    <a href="?page=${page - 1}">Înapoi</a>
                @endif
                <span>Pagina ${page}</span>
                @if(report.more())
                    <a href="?page=${page + 1}">Înainte</a>
                @endif
            </nav>
        @endif
    </section>
`)
