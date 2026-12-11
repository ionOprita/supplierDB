@import gg.jte.Content
@import java.util.List
@import ro.sellfluence.app.DeveloperDocs.Entry

@param String userName
@param String userRole
@param String pageTitle
@param List<Entry> documents = List.of()
@param Content article = null
@param boolean showPageTitle = true

@template.layout(userName = userName, userRole = userRole, pageTitle = pageTitle, showPageTitle = showPageTitle, content = @`
    @if(article != null)
        <p><a href="/admin/docs">All developer docs</a></p>
        <article class="developer-doc">${article}</article>
    @elseif(documents.isEmpty())
        <p>No documents are available.</p>
    @else
        <ul class="developer-doc-list">
            @for(var document : documents)
                <li><a href="/admin/docs/${document.filename()}">${document.title()}</a></li>
            @endfor
        </ul>
    @endif
`)
