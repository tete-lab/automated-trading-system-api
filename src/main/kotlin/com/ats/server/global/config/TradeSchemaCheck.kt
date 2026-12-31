package com.ats.server.global.config

import com.ats.server.domain.token.entity.Token
import com.ats.server.domain.trade.entity.BrokerBalance
import com.ats.server.domain.trade.entity.BrokerHolding
import com.ats.server.domain.trade.entity.BrokerOrder
import com.ats.server.domain.trade.entity.MarketDay
import com.ats.server.domain.trade.entity.TradeLog
import com.ats.server.domain.trade.entity.TradeOrder
import com.ats.server.domain.trade.entity.TradePositionStop
import com.ats.server.domain.trade.entity.TradeSetting
import com.ats.server.domain.trade.entity.TradeSignal
import jakarta.persistence.EntityManagerFactory
import jakarta.persistence.Table
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.persister.entity.AbstractEntityPersister
import org.springframework.beans.factory.InitializingBean
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

/**
 * db/002_autotrade.sql이 만든 테이블, 칸, 유일 제약이 모두 있는지 기동할 때 확인한다. 데이터는 읽지 않는다.
 * 없으면 서버가 뜨지 않아, 배포 스크립트가 이전 버전으로 자동 복구한다.
 */
@Component
class TradeSchemaCheck(private val entityManagerFactory: EntityManagerFactory, private val jdbc: JdbcTemplate) : InitializingBean {

    override fun afterPropertiesSet() {
        val problems = ENTITIES.mapNotNull(::problem)
        check(problems.isEmpty()) { "자동매매 테이블이 준비되지 않았습니다. db/002_autotrade.sql을 실행한 뒤 다시 시작하세요. (${problems.joinToString()})" }
    }

    private fun problem(entity: Class<*>): String? {
        val table = entityManagerFactory.unwrap(SessionFactoryImplementor::class.java).mappingMetamodel.getEntityDescriptor(entity) as AbstractEntityPersister
        val columns = table.keyColumnNames.toList() + table.propertyNames.flatMap { table.getPropertyColumnNames(it).toList() }
        fun readable(select: String) = try {
            jdbc.query("select $select from ${table.tableName} where 1 = 0") { _, _ -> }
            true
        } catch (e: DataAccessException) {
            // 연결이 끊긴 것을 테이블이 없는 것으로 잘못 알리지 않는다.
            jdbc.queryForObject("select 1", Int::class.java)
            false
        }
        if (readable(columns.joinToString())) return missingUnique(entity, table.tableName)
        if (!readable("1")) return "${table.tableName} 테이블 없음"
        return "${table.tableName} 테이블에 ${columns.filterNot(::readable).joinToString()} 칸 없음"
    }

    // 같은 주문이 두 번 저장되는 것을 막는 마지막 장치라서, 이름이 아니라 실제로 묶인 칸을 본다.
    private fun missingUnique(entity: Class<*>, table: String): String? {
        val expected = entity.getAnnotation(Table::class.java).uniqueConstraints.map { it.columnNames.toSet() }
        if (expected.isEmpty()) return null
        val existing = jdbc.execute(ConnectionCallback { connection ->
            listOf(table, table.uppercase()).flatMap { name ->
                connection.metaData.getIndexInfo(connection.catalog, null, name, true, true).use { rows ->
                    generateSequence { if (rows.next()) rows.getString("INDEX_NAME") to rows.getString("COLUMN_NAME") else null }.toList()
                }
            }
        })!!.filter { it.first != null && it.second != null }.groupBy({ it.first }, { it.second.lowercase() }).values.map { it.toSet() }
        return expected.firstOrNull { it !in existing }?.let { "$table 테이블에 ${it.joinToString()} 유일 제약 없음" }
    }

    companion object {
        private val ENTITIES = listOf(
            Token::class.java, TradeSetting::class.java, TradeSignal::class.java, TradeOrder::class.java, TradePositionStop::class.java, TradeLog::class.java,
            BrokerBalance::class.java, BrokerHolding::class.java, BrokerOrder::class.java, MarketDay::class.java,
        )
    }
}
