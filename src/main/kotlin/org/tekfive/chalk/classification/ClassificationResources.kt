package org.tekfive.chalk.classification

import org.tekfive.chalk.resource.ResourceType
import java.util.UUID

/** The resource types the classification definitions have in audit history. An ID is never reused. */
object ClassificationResources {
    val dataType = ResourceType(UUID.fromString("3052e7c8-5343-4770-b2ce-03db08b6d597"), "Data type")
    val dataLabel = ResourceType(UUID.fromString("17d3c9b7-a888-475a-b717-10a6d6552894"), "Label")
    val sensitivityLevel = ResourceType(UUID.fromString("c42cad3f-7f09-40a2-8d9f-805571b54f4a"), "Sensitivity level")
    val sensitivityRule = ResourceType(UUID.fromString("28fdec18-0109-42c5-9528-ce578896ad93"), "Sensitivity rule")
    val counterpartyRating = ResourceType(
        UUID.fromString("4404beda-858a-491b-9d2a-20a1201ad38a"),
        "Counterparty rating",
    )
}
