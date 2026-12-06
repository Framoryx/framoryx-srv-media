package com.clau.framoryxsrvmedia.application.exception

class PersistenceConflictException(cause: Throwable) : PersistenceException("Já existe um registro com a identidade informada.", cause)
