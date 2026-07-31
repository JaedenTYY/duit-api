package com.duit.privacy

import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.core.io.Resource
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import reactor.core.publisher.Mono
import java.util.UUID

@RestController
@RequestMapping("/privacy")
class PrivacyController(
    private val privacyService: PrivacyService,
    private val exportService: ExportService
) {

    @DeleteMapping("/account")
    fun deleteAccount(@AuthenticationPrincipal userId: UUID): Mono<ResponseEntity<Void>> {
        return privacyService.deleteAccount(userId)
            .then(Mono.just(ResponseEntity.noContent().build()))
    }

    @GetMapping("/export")
    fun exportData(@AuthenticationPrincipal userId: UUID): Mono<ResponseEntity<Resource>> {
        return exportService.exportUserData(userId)
            .map { resource ->
                ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"duit-export-${userId}.zip\"")
                    .body(resource)
            }
    }
}
