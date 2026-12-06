package com.clau.framoryxsrvmedia.adapter.out.persistence

import com.clau.framoryxsrvmedia.adapter.observability.IntegrationExecutor
import com.clau.framoryxsrvmedia.application.exception.PersistenceConflictException
import com.clau.framoryxsrvmedia.application.exception.PersistenceConstraintException
import com.clau.framoryxsrvmedia.application.exception.PersistenceException
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionException
import org.springframework.transaction.support.TransactionTemplate

class DatabaseExecutor(
    private val integrations: IntegrationExecutor,
    manager: PlatformTransactionManager,
) {
    private val transactions = TransactionTemplate(manager)
    private val reads = TransactionTemplate(manager).apply { isReadOnly = true }

    fun <T> execute(operation: String, action: () -> T): T = integrations.execute("postgresql", operation) {
        try {
            action()
        } catch (failure: DuplicateKeyException) {
            throw PersistenceConflictException(failure)
        } catch (failure: DataIntegrityViolationException) {
            throw PersistenceConstraintException(failure)
        } catch (failure: DataAccessException) {
            throw PersistenceException("Falha ao acessar a persistência.", failure)
        } catch (failure: TransactionException) {
            throw PersistenceException("Falha na transação de persistência; reconcilie o resultado antes de repetir a operação.", failure)
        }
    }

    fun <T> read(operation: String, action: () -> T): T? = execute(operation) {
        reads.execute { action() }
    }

    fun write(operation: String, action: () -> Unit) = execute(operation) {
        transactions.executeWithoutResult { action() }
    }
}
