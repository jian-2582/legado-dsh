// Shared jsLib helpers: take the invocation's java host explicitly.
function corpusSearch(api, html, base) {
    return api.dom.parse(html, base).select('.book').map(function(node) {
        var link = node.first('a');
        return {name: link.text(), bookUrl: link.attr('abs:href'), author: node.first('.author').text()};
    });
}
function corpusInfo(api, html, book) {
    var doc = api.dom.parse(html, book.bookUrl);
    return {bookUrl: book.bookUrl, name: doc.first('h1').text(), author: doc.first('.author').text(),
        tocUrl: doc.first('#toc').attr('abs:href')};
}
function corpusChapters(api, html, book) {
    return api.dom.parse(html, book.tocUrl).select('#toc a').map(function(link) {
        return {title: link.text(), url: link.attr('abs:href')};
    });
}
function corpusContent(api, html) {
    return api.dom.parse(html).select('#content p').map(function(p) {
        return api.font.decode(p.text(), 'corpus');
    }).join('\n');
}
