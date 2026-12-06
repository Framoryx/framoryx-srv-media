package com.clau.framoryxsrvmedia.application.exception

class PersistenceConstraintException(cause: Throwable) : PersistenceException("O registro viola uma restrição de integridade da persistência.", cause)
