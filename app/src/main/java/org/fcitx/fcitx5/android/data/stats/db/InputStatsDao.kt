/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.data.stats.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * 输入统计数据访问层。
 * 统计维度：日/周/月/全部；字数（中文/英文单词/数字/标点/总字符）；最常用词汇。
 */
@Dao
interface InputStatsDao {

    /* ===== 每日聚合 ===== */

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDaily(stats: InputDailyStats)

    /** 累加更新某日各项计数（不存在则插入）。 */
    @Query("""
        UPDATE ${InputDailyStats.TABLE_NAME}
        SET chineseChars = chineseChars + :chinese,
            englishWords = englishWords + :english,
            digits = digits + :digits,
            punctuation = punctuation + :punct,
            totalChars = totalChars + :total,
            commitCount = commitCount + 1,
            updatedAt = :updatedAt
        WHERE date = :date
    """)
    suspend fun addDaily(date: String, chinese: Long, english: Long, digits: Long, punct: Long, total: Long, updatedAt: Long): Int

    @Query("SELECT * FROM ${InputDailyStats.TABLE_NAME} WHERE date = :date LIMIT 1")
    suspend fun getDaily(date: String): InputDailyStats?

    @Query("SELECT * FROM ${InputDailyStats.TABLE_NAME} WHERE date >= :from AND date <= :to")
    suspend fun getDailyRange(from: String, to: String): List<InputDailyStats>

    @Query("SELECT * FROM ${InputDailyStats.TABLE_NAME} WHERE date >= :from")
    suspend fun getDailyFrom(from: String): List<InputDailyStats>

    @Query("SELECT * FROM ${InputDailyStats.TABLE_NAME}")
    suspend fun getAllDaily(): List<InputDailyStats>

    /** 最早一天（年度报告「未知 → 2026.12.28」这类起点的真实依据）；没有数据返回 null。 */
    @Query("SELECT MIN(date) FROM ${InputDailyStats.TABLE_NAME}")
    suspend fun minDailyDate(): String?

    /* ===== 年度 × 词 ===== */

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertWordYear(row: WordYearStats)

    @Query("""
        UPDATE ${WordYearStats.TABLE_NAME}
        SET count = count + 1, updatedAt = :updatedAt
        WHERE word = :word AND year = :year
    """)
    suspend fun bumpWordYear(word: String, year: Int, updatedAt: Long): Int

    @Query("SELECT * FROM ${WordYearStats.TABLE_NAME} WHERE year = :year ORDER BY count DESC, updatedAt DESC LIMIT :limit")
    suspend fun topWordsOfYear(year: Int, limit: Int): List<WordYearStats>

    @Query("SELECT COUNT(*) FROM ${WordYearStats.TABLE_NAME} WHERE year = :year")
    suspend fun wordCountOfYear(year: Int): Long

    /* ===== 年度 × 小时 ===== */

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertHour(row: InputHourStats)

    @Query("""
        UPDATE ${InputHourStats.TABLE_NAME}
        SET chars = chars + :chars, commits = commits + 1, updatedAt = :updatedAt
        WHERE year = :year AND hour = :hour
    """)
    suspend fun bumpHour(year: Int, hour: Int, chars: Long, updatedAt: Long): Int

    @Query("SELECT * FROM ${InputHourStats.TABLE_NAME} WHERE year = :year ORDER BY hour ASC")
    suspend fun hoursOfYear(year: Int): List<InputHourStats>

    /* ===== 高频词汇 ===== */

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertWord(word: FreqWord)

    @Query("""
        UPDATE ${FreqWord.TABLE_NAME}
        SET count = count + 1, updatedAt = :updatedAt
        WHERE word = :word
    """)
    suspend fun bumpWord(word: String, updatedAt: Long): Int

    /** 读取高频词 TOP N（按次数倒序）。 */
    @Query("SELECT * FROM ${FreqWord.TABLE_NAME} ORDER BY count DESC LIMIT :limit")
    suspend fun topWords(limit: Int): List<FreqWord>

    /** TOP 词汇按最近活跃时间筛选；统计表只有聚合计数，不能伪造区间内计数。 */
    @Query("SELECT * FROM ${FreqWord.TABLE_NAME} WHERE updatedAt >= :fromMillis ORDER BY count DESC, updatedAt DESC, word ASC LIMIT :limit OFFSET :offset")
    suspend fun topWordsSince(fromMillis: Long, limit: Int, offset: Int): List<FreqWord>

    /** Search the complete table; fromMillis is a recency filter, not a frequency window. */
    @Query("SELECT * FROM ${FreqWord.TABLE_NAME} WHERE instr(lower(word), lower(:query)) > 0 AND (:fromMillis = 0 OR updatedAt >= :fromMillis) ORDER BY count DESC, updatedAt DESC, word ASC LIMIT :limit OFFSET :offset")
    suspend fun searchWords(query: String, fromMillis: Long, limit: Int, offset: Int): List<FreqWord>

    @Query("DELETE FROM ${FreqWord.TABLE_NAME} WHERE word = :word")
    suspend fun deleteWord(word: String): Int

    @Query("SELECT COUNT(*) FROM ${FreqWord.TABLE_NAME}")
    suspend fun wordCount(): Long

    @Query("SELECT * FROM ${FreqWord.TABLE_NAME} ORDER BY count DESC, updatedAt DESC")
    suspend fun allWords(): List<FreqWord>

    /* ===== 会话（预留） ===== */

    /** 写入会话聚合行；返回自增 id（0 = 新行还没落库）。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: InputSession): Long

    @Query("SELECT COUNT(*) FROM ${InputSession.TABLE_NAME}")
    suspend fun sessionCount(): Long

    /** 某段区间内的会话（年度报告用：按 startTime 落在区间内统计）。 */
    @Query("SELECT * FROM ${InputSession.TABLE_NAME} WHERE startTime >= :from AND startTime < :to ORDER BY startTime ASC")
    suspend fun sessionsBetween(from: Long, to: Long): List<InputSession>

    @Query("SELECT COALESCE(SUM(charCount), 0) FROM ${InputSession.TABLE_NAME}")
    suspend fun totalSessionChars(): Long

    /* ===== 清空 ===== */

    @Query("DELETE FROM ${InputDailyStats.TABLE_NAME}")
    suspend fun deleteAllDaily()

    @Query("DELETE FROM ${FreqWord.TABLE_NAME}")
    suspend fun deleteAllWords()

    @Query("DELETE FROM ${InputSession.TABLE_NAME}")
    suspend fun deleteAllSessions()

    @Query("DELETE FROM ${WordYearStats.TABLE_NAME}")
    suspend fun deleteAllWordYear()

    @Query("DELETE FROM ${InputHourStats.TABLE_NAME}")
    suspend fun deleteAllHour()

    /* ===== 连续性词汇关联（联想预测根本数据） ===== */

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAssoc(assoc: WordAssoc)

    @Query("""
        UPDATE ${WordAssoc.TABLE_NAME}
        SET count = count + 1, updatedAt = :updatedAt
        WHERE key = :key
    """)
    suspend fun bumpAssoc(key: String, updatedAt: Long): Int

    /** 按前一词查联想候选（count 倒序），功能 2 预测主查询。 */
    @Query("""
        SELECT * FROM ${WordAssoc.TABLE_NAME}
        WHERE prev = :prev
        ORDER BY count DESC, updatedAt DESC
        LIMIT :limit
    """)
    suspend fun assocFor(prev: String, limit: Int): List<WordAssoc>

    @Query("SELECT * FROM ${WordAssoc.TABLE_NAME} ORDER BY count DESC, updatedAt DESC LIMIT :limit")
    suspend fun allAssoc(limit: Int): List<WordAssoc>

    /** Search the complete association table without LIKE wildcard semantics. */
    @Query("SELECT * FROM ${WordAssoc.TABLE_NAME} WHERE (instr(lower(prev), lower(:query)) > 0 OR instr(lower(next), lower(:query)) > 0) ORDER BY count DESC, updatedAt DESC LIMIT :limit")
    suspend fun searchAssoc(query: String, limit: Int): List<WordAssoc>

    @Query("SELECT COUNT(*) FROM ${WordAssoc.TABLE_NAME}")
    suspend fun assocCount(): Long

    @Query("DELETE FROM ${WordAssoc.TABLE_NAME}")
    suspend fun deleteAllAssoc()

    @Query("DELETE FROM ${WordAssoc.TABLE_NAME} WHERE `key` = :key")
    suspend fun deleteAssoc(key: String): Int

    /* ===== 自学习错拼/习惯码映射（功能 3 纠错） ===== */

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertPinyinCorrect(pc: PinyinCorrect)

    @Query("""
        UPDATE ${PinyinCorrect.TABLE_NAME}
        SET count = count + 1, updatedAt = :updatedAt
        WHERE key = :key
    """)
    suspend fun bumpPinyinCorrect(key: String, updatedAt: Long): Int

    /** 按输入码查自学习纠错候选（count 倒序，跨类型合并靠 type 列区分）。 */
    @Query("""
        SELECT * FROM ${PinyinCorrect.TABLE_NAME}
        WHERE wrong = :wrong
        ORDER BY count DESC, updatedAt DESC
        LIMIT :limit
    """)
    suspend fun pinyinCorrectFor(wrong: String, limit: Int): List<PinyinCorrect>

    @Query("SELECT COUNT(*) FROM ${PinyinCorrect.TABLE_NAME}")
    suspend fun pinyinCorrectCount(): Long

    @Query("SELECT * FROM ${PinyinCorrect.TABLE_NAME} ORDER BY count DESC, updatedAt DESC")
    suspend fun allPinyinCorrect(): List<PinyinCorrect>

    /** 读取全部自学习习惯码映射（供导出联想词表；count 倒序）。 */
    @Query("""
        SELECT * FROM ${PinyinCorrect.TABLE_NAME}
        WHERE type = ${PinyinCorrect.TYPE_HABIT}
        ORDER BY count DESC, updatedAt DESC
        LIMIT :limit
    """)
    suspend fun habitMappings(limit: Int): List<PinyinCorrect>

    @Query("DELETE FROM ${PinyinCorrect.TABLE_NAME}")
    suspend fun deleteAllPinyinCorrect()
}
