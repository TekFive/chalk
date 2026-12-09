package org.tekfive.chalk.audit

import org.tekfive.chalk.classification.AuditFailureMode
import org.tekfive.chalk.resource.ResourceRef
import org.tekfive.jfk.JsonObject
import java.time.Instant
import java.util.UUID

/**
 * One thing that happened, before it has a place in a chain.
 *
 * [entryId] identifies the entry from the moment it is created, so a stage can deliver it more than once and the
 * chain still stores it once. [action] is the host's own label, such as `workflow.step.send`. [actionId] groups the
 * entries of one request or job. [policyVersion] is the classification in force when the event happened.
 * [kindId] names the event kind of an `Occurred` entry.
 * [retainUntil] is the earliest moment the entry's payload may be removed; with none it is kept for good.
 */
data class AuditEntry(
    val entryId: UUID,
    val chain: String,
    val eventType: EventType,
    val action: String,
    val actor: ResourceRef,
    val decision: AuditDecision,
    val occurredAt: Instant,
    val context: ResourceRef? = null,
    val target: ResourceRef? = null,
    val counterparty: ResourceRef? = null,
    val reasonCode: String? = null,
    val policyVersion: Long? = null,
    val actionId: UUID? = null,
    val kindId: UUID? = null,
    val failureMode: AuditFailureMode? = null,
    val retainUntil: Instant? = null,
    val payload: JsonObject? = null,
) {
    /** The entry's fields other than its payload, with absent fields left out. */
    internal fun headerFields(): MutableMap<String, Any?> {
        val fields = mutableMapOf<String, Any?>(
            "entryId" to entryId.toString(),
            "chain" to chain,
            "eventType" to eventType.id,
            "action" to action,
            "actor" to refFields(actor),
            "decision" to decision.id,
            "occurredAt" to occurredAt.toEpochMilli(),
        )
        if (context != null) {
            fields["context"] = refFields(context)
        }
        if (target != null) {
            fields["target"] = refFields(target)
        }
        if (counterparty != null) {
            fields["counterparty"] = refFields(counterparty)
        }
        if (reasonCode != null) {
            fields["reasonCode"] = reasonCode
        }
        if (policyVersion != null) {
            fields["policyVersion"] = policyVersion
        }
        if (actionId != null) {
            fields["actionId"] = actionId.toString()
        }
        if (kindId != null) {
            fields["kindId"] = kindId.toString()
        }
        if (failureMode != null) {
            fields["failureMode"] = failureMode.id
        }
        if (retainUntil != null) {
            fields["retainUntil"] = retainUntil.toEpochMilli()
        }
        return fields
    }

    fun toJsonObject(): JsonObject {
        val fields = headerFields()
        if (payload != null) {
            fields["payload"] = payload
        }
        return JsonObject(fields)
    }

    companion object {
        fun fromJson(json: JsonObject): AuditEntry {
            val failureModeId = json["failureMode"].int
            val failureMode = if (failureModeId == null) {
                null
            } else {
                AuditFailureMode.findById(failureModeId)
            }

            return AuditEntry(
                entryId = json.reqUuid("entryId"),
                chain = json.reqString("chain"),
                eventType = EventType.findById(json["eventType"].reqInt),
                action = json.reqString("action"),
                actor = ref(json.reqObj("actor")),
                decision = AuditDecision.findById(json["decision"].reqInt),
                occurredAt = Instant.ofEpochMilli(json.reqLong("occurredAt")),
                context = optionalRef(json.obj("context")),
                target = optionalRef(json.obj("target")),
                counterparty = optionalRef(json.obj("counterparty")),
                reasonCode = json.string("reasonCode"),
                policyVersion = json.long("policyVersion"),
                actionId = json.uuid("actionId"),
                kindId = json.uuid("kindId"),
                failureMode = failureMode,
                retainUntil = json.long("retainUntil")?.let { Instant.ofEpochMilli(it) },
                payload = json.obj("payload"),
            )
        }

        private fun refFields(ref: ResourceRef): JsonObject {
            return JsonObject(mapOf("typeId" to ref.typeId.toString(), "id" to ref.id))
        }

        private fun ref(json: JsonObject): ResourceRef {
            return ResourceRef(json.reqUuid("typeId"), json.reqString("id"))
        }

        private fun optionalRef(json: JsonObject?): ResourceRef? {
            if (json == null) {
                return null
            }
            return ref(json)
        }
    }
}
