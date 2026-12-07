// Offline transport: tests inject captured fixture pages into every invocation.
var config = {bookSourceUrl:'https://corpus.invalid',bookSourceName:'Rhino 回归样例',sourceApiVersion:1};
function setup(api) {
    api.font.register('corpus', function(text) { return text.replace(/\uE001/g, '阅'); });
}
function readPage(url) {
    if (!fixturePages[url]) throw Error('Missing fixture page: '+url);
    return fixturePages[url];
}
function search(key, page) {
    return corpusSearch(java, readPage('/search?key='+encodeURIComponent(key)+'&page='+page), config.bookSourceUrl);
}
function getBookInfo(book) {
    return corpusInfo(java, readPage(book.bookUrl), book);
}
function getChapters(book) {
    return corpusChapters(java, readPage(book.tocUrl), book);
}
function getContent(chapter, book, nextChapterUrl) {
    return corpusContent(java, readPage(chapter.url));
}
