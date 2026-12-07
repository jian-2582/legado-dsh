package io.legado.app.data.dao

import androidx.room.*
import io.legado.app.data.entities.Bookmark
import kotlinx.coroutines.flow.Flow


@Dao
interface BookmarkDao {

    @get:Query(
        """
        select * from bookmarks order by bookName collate localized, bookAuthor collate localized, chapterIndex, chapterPos
    """
    )
    val all: List<Bookmark>

    @Query("select * from bookmarks order by bookName collate localized, bookAuthor collate localized, chapterIndex, chapterPos")
    fun flowAll(): Flow<List<Bookmark>>

    @Query(
        """select * from bookmarks 
        where bookName = :bookName and bookAuthor = :bookAuthor 
        order by chapterIndex"""
    )
    fun flowByBook(bookName: String, bookAuthor: String): Flow<List<Bookmark>>

    @Query(
        """SELECT * FROM bookmarks 
        where bookName = :bookName and bookAuthor = :bookAuthor 
        and (
            chapterName like '%'||:key||'%'
            or bookText like '%'||:key||'%'
            or content like '%'||:key||'%'
        )
        order by chapterIndex"""
    )
    fun flowSearch(bookName: String, bookAuthor: String, key: String): Flow<List<Bookmark>>

    @Query(
        """select * from bookmarks 
        where bookName = :bookName and bookAuthor = :bookAuthor 
        order by chapterIndex"""
    )
    fun getByBook(bookName: String, bookAuthor: String): List<Bookmark>

    @Query(
        """SELECT * FROM bookmarks 
        where bookName = :bookName and bookAuthor = :bookAuthor 
        and (
            chapterName like '%'||:key||'%'
            or bookText like '%'||:key||'%'
            or content like '%'||:key||'%'
        )
        order by chapterIndex"""
    )
    fun search(bookName: String, bookAuthor: String, key: String): List<Bookmark>

    @Query("select * from bookmarks where time = :time")
    fun getByTime(time: Long): Bookmark?

    @Query("""select * from bookmarks
        where (:scoped = 0 or (bookName = :bookName and bookAuthor = :bookAuthor))
        and (:query = '' or instr(lower(bookName || char(10) || bookAuthor || char(10) ||
            chapterName || char(10) || bookText || char(10) || content), lower(:query)) > 0)
        order by time desc limit :limit offset :offset""")
    fun notebookPage(scoped: Boolean, bookName: String, bookAuthor: String,
                     query: String, limit: Int, offset: Int): List<Bookmark>

    @Query("""select count(*) from bookmarks
        where (:scoped = 0 or (bookName = :bookName and bookAuthor = :bookAuthor))
        and (:query = '' or instr(lower(bookName || char(10) || bookAuthor || char(10) ||
            chapterName || char(10) || bookText || char(10) || content), lower(:query)) > 0)""")
    fun notebookCount(scoped: Boolean, bookName: String, bookAuthor: String, query: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertNotebook(bookmark: Bookmark)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(vararg bookmark: Bookmark)

    @Query("""update bookmarks set bookName = :newName, bookAuthor = :newAuthor
        where bookName = :oldName and bookAuthor = :oldAuthor""")
    fun renameBook(oldName: String, oldAuthor: String, newName: String, newAuthor: String)

    @Update
    fun update(bookmark: Bookmark)

    @Delete
    fun delete(vararg bookmark: Bookmark)

}
