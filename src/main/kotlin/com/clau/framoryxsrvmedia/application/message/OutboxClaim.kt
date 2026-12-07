package com.clau.framoryxsrvmedia.application.message

import java.util.UUID

data class OutboxClaim(val dispatch: ExtractionDispatch, val context: DispatchContext, val token: UUID)
