package org.tekfive.chalk.classification.model

import org.tekfive.chalk.classification.DataTypeTemplate
import org.tekfive.keep.data.DataEnum
import org.tekfive.keep.data.DataEnumColumnType

/**
 * One label a model reports and the data type template that label means. An answer whose text does not have the
 * [shape] is not believed.
 */
class ModelLabel(
    val label: String,
    val template: DataTypeTemplate,
    val shape: AnswerShape = AnswerShape.ANY,
)

/**
 * The language models a pipeline stage can ask. Each entry names a model in the worker's manifest by [key] and
 * says what the model's labels mean. A model is added here and in the manifest together.
 */
enum class ClassificationModel(
    override val id: Int,
    override val displayName: String,
    /** The model's key in the worker's manifest. */
    val key: String,
    /** The least score the worker reports, from 0 to 1. A stage's own threshold then applies on top. */
    val candidateThreshold: Double,
    /**
     * True for a model that looks for whatever labels it is given. False for a model with a fixed set of labels,
     * which reports all of them.
     */
    val isPrompted: Boolean,
    val labels: List<ModelLabel>,
) : DataEnum {
    SPACY(
        id = 1,
        displayName = "spaCy",
        key = "spacy",
        // spaCy gives no score of its own. The worker reports this fixed one for every entity.
        candidateThreshold = 0.85,
        isPrompted = false,
        labels = listOf(
            ModelLabel("PERSON", DataTypeTemplate.PERSON, AnswerShape.NAME),
            ModelLabel("GPE", DataTypeTemplate.LOCATION, AnswerShape.PLACE),
            ModelLabel("LOC", DataTypeTemplate.LOCATION, AnswerShape.PLACE),
            ModelLabel("FAC", DataTypeTemplate.LOCATION, AnswerShape.PLACE),
            ModelLabel("DATE", DataTypeTemplate.DATE_TIME, AnswerShape.DATE),
            ModelLabel("TIME", DataTypeTemplate.DATE_TIME, AnswerShape.DATE),
            ModelLabel("NORP", DataTypeTemplate.NRP, AnswerShape.NAME),
        ),
    ),
    MEDICAL(
        id = 2,
        displayName = "Medical NER",
        key = "medical",
        candidateThreshold = 0.3,
        isPrompted = false,
        labels = listOf(
            ModelLabel("DISEASE_DISORDER", DataTypeTemplate.MEDICAL_DISEASE_DISORDER, AnswerShape.WORDS),
            ModelLabel("MEDICATION", DataTypeTemplate.MEDICAL_MEDICATION, AnswerShape.WORDS),
            ModelLabel("THERAPEUTIC_PROCEDURE", DataTypeTemplate.MEDICAL_THERAPEUTIC_PROCEDURE, AnswerShape.WORDS),
            ModelLabel("DIAGNOSTIC_PROCEDURE", DataTypeTemplate.MEDICAL_DIAGNOSTIC_PROCEDURE, AnswerShape.WORDS),
            ModelLabel("CLINICAL_EVENT", DataTypeTemplate.MEDICAL_CLINICAL_EVENT, AnswerShape.WORDS),
            ModelLabel("BIOLOGICAL_ATTRIBUTE", DataTypeTemplate.MEDICAL_BIOLOGICAL_ATTRIBUTE, AnswerShape.WORDS),
            ModelLabel("BIOLOGICAL_STRUCTURE", DataTypeTemplate.MEDICAL_BIOLOGICAL_STRUCTURE, AnswerShape.WORDS),
            ModelLabel("FAMILY_HISTORY", DataTypeTemplate.MEDICAL_FAMILY_HISTORY, AnswerShape.WORDS),
            ModelLabel("HISTORY", DataTypeTemplate.MEDICAL_HISTORY, AnswerShape.WORDS),
            ModelLabel("SIGN_SYMPTOM", DataTypeTemplate.MEDICAL_SIGN_SYMPTOM, AnswerShape.WORDS),
            ModelLabel("LAB_VALUE", DataTypeTemplate.LAB_RESULT, AnswerShape.WORDS),
            ModelLabel("DOSAGE", DataTypeTemplate.MEDICAL_DOSAGE, AnswerShape.WORDS),
            ModelLabel("FREQUENCY", DataTypeTemplate.MEDICAL_DOSAGE, AnswerShape.WORDS),
            ModelLabel("ADMINISTRATION", DataTypeTemplate.MEDICAL_DOSAGE, AnswerShape.WORDS),
        ),
    ),
    GLINER(
        id = 3,
        displayName = "GLiNER",
        key = "gliner",
        candidateThreshold = 0.3,
        isPrompted = true,
        // A label is also the prompt the model is given, so each is written the way the model's card names the data.
        labels = listOf(
            ModelLabel("person", DataTypeTemplate.PERSON, AnswerShape.NAME),
            ModelLabel("address", DataTypeTemplate.LOCATION, AnswerShape.PLACE),
            ModelLabel("location", DataTypeTemplate.LOCATION, AnswerShape.PLACE),
            ModelLabel("postal code", DataTypeTemplate.LOCATION),
            ModelLabel("date of birth", DataTypeTemplate.DATE_TIME, AnswerShape.DATE),
            ModelLabel("date", DataTypeTemplate.DATE_TIME, AnswerShape.DATE),
            ModelLabel("phone number", DataTypeTemplate.PHONE_NUMBER),
            ModelLabel("fax number", DataTypeTemplate.PHONE_NUMBER),
            ModelLabel("email address", DataTypeTemplate.EMAIL_ADDRESS),
            ModelLabel("ip address", DataTypeTemplate.IP_ADDRESS),
            ModelLabel("social security number", DataTypeTemplate.US_SSN),
            ModelLabel("credit card number", DataTypeTemplate.CREDIT_CARD),
            ModelLabel("iban", DataTypeTemplate.IBAN_CODE),
            ModelLabel("bank account number", DataTypeTemplate.ACCOUNT_NUMBER),
            ModelLabel("health insurance id number", DataTypeTemplate.HEALTH_PLAN_MEMBER_ID),
            ModelLabel("license plate number", DataTypeTemplate.VEHICLE_IDENTIFIER),
            ModelLabel("vehicle registration number", DataTypeTemplate.VEHICLE_IDENTIFIER),
            ModelLabel("blood type", DataTypeTemplate.BLOOD_TYPE),
            ModelLabel("medication", DataTypeTemplate.MEDICAL_MEDICATION),
            ModelLabel("medical condition", DataTypeTemplate.MEDICAL_DISEASE_DISORDER),
        ),
    ),
    ;

    companion object : DataEnumColumnType<ClassificationModel>()
}
