package com.clau.framoryxsrvmedia.adapter.`in`.coordination

import com.clau.framoryxsrvmedia.application.coordination.CoordinationRejection
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity

internal enum class CoordinationProblem(private val status: Int, private val title: String, private val detail: String) {
    INVALID_REQUEST(400, "Requisição inválida", "O corpo não atende ao contrato de coordenação."),
    UNAUTHENTICATED(401, "Não autenticado", "A identidade do chamador não foi comprovada."),
    FORBIDDEN(403, "Acesso negado", "O chamador não tem permissão para esta operação."),
    JOB_NOT_FOUND(404, "Não encontrado", "O job informado não está disponível."),
    JOB_NOT_ELIGIBLE(409, "Conflito", "O job não é elegível para nova aquisição."),
    ATTEMPT_UNAVAILABLE(409, "Conflito", "Outra aquisição detém a tentativa vigente."),
    ATTEMPT_OBSOLETE(409, "Conflito", "A tentativa expirou, foi encerrada ou substituída."),
    RESULT_CONFLICT(409, "Conflito", "Já existe um resultado aceito diferente para a tentativa."),
    FAILURE_CONFLICT(409, "Conflito", "Já existe uma falha registrada diferente para a tentativa."),
    INTERNAL_ERROR(500, "Erro interno", "Não foi possível concluir a operação. O estado pode ter sido alterado."),
    COORDINATION_UNAVAILABLE(503, "Serviço indisponível", "A coordenação está temporariamente indisponível. Consulte o estado antes de repetir a operação.");

    fun response(): CoordinationResponse = ResponseEntity.status(status)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON).cacheControl(CacheControl.noStore())
        .body(mapOf("type" to "about:blank", "title" to title, "status" to status, "detail" to detail, "code" to name.lowercase()))
}

internal fun CoordinationRejection.problem() = when (this) {
    CoordinationRejection.INVALID_RESULT -> CoordinationProblem.INVALID_REQUEST
    CoordinationRejection.ACQUISITION_OWNER_MISMATCH -> CoordinationProblem.FORBIDDEN
    CoordinationRejection.JOB_NOT_FOUND -> CoordinationProblem.JOB_NOT_FOUND
    CoordinationRejection.JOB_NOT_ELIGIBLE -> CoordinationProblem.JOB_NOT_ELIGIBLE
    CoordinationRejection.ATTEMPT_UNAVAILABLE -> CoordinationProblem.ATTEMPT_UNAVAILABLE
    CoordinationRejection.ATTEMPT_OBSOLETE -> CoordinationProblem.ATTEMPT_OBSOLETE
    CoordinationRejection.RESULT_CONFLICT -> CoordinationProblem.RESULT_CONFLICT
    CoordinationRejection.FAILURE_CONFLICT -> CoordinationProblem.FAILURE_CONFLICT
}
