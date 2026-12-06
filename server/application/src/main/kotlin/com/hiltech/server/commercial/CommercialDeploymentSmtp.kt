package com.hiltech.server.commercial

import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Value
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Component
import java.util.UUID

@Component
class CommercialDeploymentSmtp(
    private val mail: ObjectProvider<JavaMailSender>,
    @Value("\${hiltech.commercial.legacy-mail-company:}") private val company: String,
    @Value("\${hiltech.commercial.email-from:}") private val from: String,
) {
    internal fun forSending(organization: UUID): Pair<JavaMailSender, String>? {
        if (company != organization.toString() || from.isBlank()) return null
        return mail.ifAvailable?.let { it to from }
    }
}
