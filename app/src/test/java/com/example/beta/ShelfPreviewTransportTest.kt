package com.example.beta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ShelfPreviewTransportTest {
    private val instruction = "buy milk and maybe curd"

    @Test fun individualsIsPinnedToCountedPostAndNeverRetriedWithLegacyBodyOrRoute() {
        val source="Two \"pears\""
        val expected=requireNotNull(CountedShelfReview.privateContract(true,false,CountedShelfReview.BASE,true))
        val call=ShelfPreviewTransport.CountedPost(source,"gemini","fictional",expected)
        val reply="""{"contract_version":"counted-shelf-individuals-v1","source_product_spans":[[0,${source.length}]],"rows":[{"start_utf16":0,"end_utf16":${source.length},"count":2,"outer":"piece","state":"held","listing":null,"unit_paise":null}]}"""
        var requests=0
        fun intercepted(path:String,body:String):String {
            requests++
            assertEquals("/swiggy/intent/counted-shelf-preview",path)
            val fields=(JsonParser(body).parseStrict() as JsonValue.Obj).members
            assertEquals(mapOf("instruction" to source,"provider" to "gemini","addressId" to "fictional","view" to "individuals").mapValues { JsonValue.Str(it.value) },fields)
            return reply
        }
        assertEquals(source,call.readOnce(::intercepted).single().source)
        assertEquals(1,requests)
        val downgraded=reply.replace("counted-shelf-individuals-v1","counted-shelf-preview-v1").replace("piece","bottle")
            .replace("\"source_product_spans\":[[0,${source.length}]],","")
        assertThrows(Exception::class.java) { call.readOnce { path,body -> intercepted(path,body); downgraded } }
        assertEquals(2,requests)
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.requestBody(
            ShelfPreviewTransport.Request(source,"gemini","fictional",view="individuals")) }
    }

    @Test fun privateDefaultSendsOriginalV72BodyAndRejectsUnsolicitedUpgrade() {
        val source="Two bottles"
        val expected=requireNotNull(CountedShelfReview.privateContract(true,false,CountedShelfReview.BASE,false))
        val call=ShelfPreviewTransport.CountedPost(source,"gemini","fictional",expected)
        val reply="""{"contract_version":"counted-shelf-preview-v1","rows":[{"start_utf16":0,"end_utf16":${source.length},"count":2,"outer":"bottle","state":"held","listing":null,"unit_paise":null}]}"""
        var requests=0
        fun intercepted(path:String,body:String):String {
            requests++
            assertEquals(CountedShelfReview.PATH,path)
            assertEquals(ShelfPreviewTransport.requestBody(ShelfPreviewTransport.Request(source,"gemini","fictional")),body)
            return reply
        }
        assertEquals(source,call.readOnce(::intercepted).single().source)
        assertThrows(Exception::class.java) { call.readOnce { path,body -> intercepted(path,body).replace("counted-shelf-preview-v1","counted-shelf-individuals-v1") } }
        assertEquals(2,requests)
    }

    @Test
    fun requestBodyContainsOnlyExplicitPreviewInputs() {
        val body = ShelfPreviewTransport.requestBody(
            ShelfPreviewTransport.Request(instruction, "gemini", "address-7")
        )
        val parsed = JsonParser(body).parseStrict() as JsonValue.Obj
        assertEquals(setOf("instruction", "provider", "addressId"), parsed.members.keys)
        assertEquals("address-7", (parsed.members["addressId"] as JsonValue.Str).value)
        assertEquals("/swiggy/intent/shelf-preview", ShelfPreviewTransport.PATH)
        val packBody = ShelfPreviewTransport.requestBody(
            ShelfPreviewTransport.Request(instruction, "gemini", "address-7", view = "pack")
        )
        assertEquals(setOf("instruction", "provider", "addressId", "view"),
            (JsonParser(packBody).parseStrict() as JsonValue.Obj).members.keys)
    }

    @Test
    fun parsesEverySegmentAndRetainsAliasesAndUnknownOfferEvidence() {
        val body = """
            {"contract_version":"grocery-shelf-preview-v1","segments":[
              {"start_utf16":0,"end_utf16":9,"kind":"product","query":"milk","shelf":
                {"status":"returned","candidate_count":2,"offers":[
                  {"kind":"same","status":"observed","label":"Milk 1L","observed_price":60},
                  {"kind":"unknown","status":"observed","label":"Unclassified","observed_price":55}]}},
              {"start_utf16":9,"end_utf16":13,"kind":"context","query":""},
              {"start_utf16":13,"end_utf16":18,"kind":"unclear","query":""},
              {"start_utf16":18,"end_utf16":19,"kind":"context","query":""},
              {"start_utf16":19,"end_utf16":23,"kind":"product","query":"curd","shelf":
                {"status":"no_candidates","candidate_count":0,"offers":[]}}
            ]}
        """.trimIndent()

        val preview = ShelfPreviewTransport.parse(body, instruction)
        assertEquals(5, preview.segments.size)
        assertEquals("product", preview.segments[0].kind)
        assertEquals(2, preview.segments[0].shelf?.candidateCount)
        assertEquals("60", preview.segments[0].shelf?.offers?.first()?.observedPrice)
        assertEquals("unknown", preview.segments[0].shelf?.offers?.last()?.kind)
        assertEquals("55", preview.segments[0].shelf?.offers?.last()?.observedPrice)
        assertEquals("context", preview.segments[1].kind)
        assertNull(preview.segments[1].shelf)
        assertEquals("unclear", preview.segments[2].kind)
        assertNull(preview.segments[2].shelf)
        assertEquals("curd", preview.segments[4].query)
    }

    @Test
    fun productWithoutShelfFailsClosed() {
        val body = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":9,"kind":"product","query":"milk"}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(body, instruction) }
    }

    @Test
    fun invalidOffsetsAndWrongContractFailClosed() {
        val invalidOffset = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":2,"kind":"unclear","query":""}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(invalidOffset, instruction) }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parse("""{"contract_version":"other","segments":[]}""", instruction)
        }
    }

    @Test
    fun rejectsSourceGapsUnknownKindsAndExtraNonProductFields() {
        val gap = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":3,"kind":"unclear","query":""},
            {"start_utf16":4,"end_utf16":23,"kind":"unclear","query":""}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(gap, instruction) }

        val unknown = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"alias","query":""}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(unknown, instruction) }

        val extra = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"context","query":"","shelf":{}}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(extra, instruction) }

        val overlap = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":10,"kind":"unclear","query":""},
            {"start_utf16":9,"end_utf16":23,"kind":"unclear","query":""}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(overlap, instruction) }

        val missingTail = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":22,"kind":"unclear","query":""}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(missingTail, instruction) }
    }

    @Test
    fun rejectsInconsistentOffersAndNonPositivePrices() {
        val sameNotObserved = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"product","query":"groceries","shelf":
              {"status":"returned","candidate_count":1,"offers":[{"kind":"same","status":"unverified_offer"}]}}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(sameNotObserved, instruction) }

        val nanPrice = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"product","query":"groceries","shelf":
              {"status":"returned","candidate_count":1,"offers":[{"kind":"different","status":"observed","label":"Tea","observed_price":"NaN"}]}}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(nanPrice, instruction) }
        for (price in listOf("0", "-1", "10000001", "\"55\"")) {
            assertThrows(IllegalArgumentException::class.java) {
                ShelfPreviewTransport.parse(nanPrice.replace("\"NaN\"", price), instruction)
            }
        }

        val metadataMissing = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"product","query":"groceries","shelf":
              {"status":"returned","candidate_count":1,"offers":[{"kind":"different","status":"observed","label":"Milk"}]}}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(metadataMissing, instruction) }

        val invalidUnverified = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"product","query":"groceries","shelf":
              {"status":"returned","candidate_count":1,"offers":[{"kind":"unknown","status":"unverified_offer","label":"Milk"}]}}]}"""
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(invalidUnverified, instruction) }
    }

    @Test
    fun parsesSerializedTimeoutOfferAndSearchLimit() {
        val timeoutResponse = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"product","query":"groceries","shelf":
              {"status":"returned","candidate_count":1,"offers":[{"kind":"unknown","status":"not_observed","label":"Milk 1L","observed_price":55.00}]}}]}"""
        val offer = ShelfPreviewTransport.parse(timeoutResponse, instruction).segments.single().shelf!!.offers.single()
        assertEquals("unknown", offer.kind)
        assertEquals("not_observed", offer.status)
        assertEquals("Milk 1L", offer.label)
        assertEquals("55.00", offer.observedPrice)

        val limit = """{"contract_version":"grocery-shelf-preview-v1","segments":[
            {"start_utf16":0,"end_utf16":23,"kind":"product","query":"groceries","shelf":
              {"status":"search_limit","candidate_count":null,"offers":[]}}]}"""
        assertEquals("search_limit", ShelfPreviewTransport.parse(limit, instruction).segments.single().shelf?.status)
    }

    @Test
    fun parsesOptInPackReviewWithoutConvertingItToApproval() {
        val source = "2 x 100g milk"
        val body = """{"contract_version":"grocery-shelf-pack-preview-v2","segments":[
          {"start_utf16":0,"end_utf16":13,"kind":"product","query":"milk",
           "requested":{"state":"proposed","quantity":{"ref":"n0:1","value":2,"unit":"count"},
             "per_pack":{"ref":"n4:7","value":100,"unit":"g"}},
           "shelf":{"status":"returned","candidate_count":1,"offers":[
             {"kind":"same","status":"observed","label":"Milk 100g","observed_price":50,"size_relation":"equal"}]}}
        ]}"""
        val parsed = ShelfPreviewTransport.parsePack(body, source)
        assertEquals("grocery-shelf-pack-preview-v2", parsed.contractVersion)
        assertEquals(2.0, parsed.segments.single().requested?.quantity?.value)
        assertEquals("equal", parsed.segments.single().shelf?.offers?.single()?.sizeRelation)
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parsePack(body.replace("\"value\":100", "\"value\":500"), source) }
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parsePack(body.replace("\"g\"", "\"ml\""), source) }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(body.replace("\"same\"", "\"unknown\""), source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(body.replace("\"value\":2,", "\"value\":2.5,"), source)
        }
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parse(body, source) }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(body.replace("grocery-shelf-pack-preview-v2", "grocery-shelf-preview-v1"), source)
        }
    }

    @Test
    fun acceptsWrongSizeSameKindButRejectsInvalidRowOrReusedReferences() {
        val source = "2 x 100g milk and 1 x 500ml juice"
        val twoRows = """{"contract_version":"grocery-shelf-pack-preview-v2","segments":[
          {"start_utf16":0,"end_utf16":13,"kind":"product","query":"milk",
           "requested":{"state":"proposed","quantity":{"ref":"n0:1","value":2,"unit":"count"},"per_pack":{"ref":"n4:7","value":100,"unit":"g"}},
           "shelf":{"status":"returned","candidate_count":1,"offers":[{"kind":"same","status":"observed","label":"Milk 200g","observed_price":60,"size_relation":"different"}]}},
          {"start_utf16":13,"end_utf16":18,"kind":"context","query":""},
          {"start_utf16":18,"end_utf16":33,"kind":"product","query":"juice",
           "requested":{"state":"proposed","quantity":{"ref":"n18:19","value":1,"unit":"count"},"per_pack":{"ref":"n22:25","value":500,"unit":"ml"}},
           "shelf":{"status":"no_candidates","candidate_count":0,"offers":[]}}
        ]}"""
        assertEquals("different", ShelfPreviewTransport.parsePack(twoRows, source).segments.first().shelf?.offers?.single()?.sizeRelation)
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(twoRows.replace("n18:19", "n0:1"), source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(twoRows.replace("n4:7", "n18:19"), source)
        }
    }

    @Test
    fun packReviewRejectsMissingEvidenceAndApprovalLikeFields() {
        val source = "2 x 100g milk"
        val base = """{"contract_version":"grocery-shelf-pack-preview-v2","segments":[
          {"start_utf16":0,"end_utf16":13,"kind":"product","query":"milk",
           "requested":{"state":"not_stated","quantity":null,"per_pack":null},
           "shelf":{"status":"returned","candidate_count":1,"offers":[{"kind":"unknown","status":"unverified_offer","size_relation":"unknown"}]}}
        ]}"""
        assertEquals("needs_review", ShelfPreviewTransport.parsePack(base, source).segments.single().requested?.state)
        assertEquals("not_stated", ShelfPreviewTransport.parsePack(base.replace("end_utf16\":13", "end_utf16\":4"), "milk").segments.single().requested?.state)
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(base.replace("\"state\":\"not_stated\",\"quantity\":null,\"per_pack\":null",
                "\"state\":\"proposed\",\"quantity\":null,\"per_pack\":null"), source)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(base.replace("\"size_relation\":\"unknown\"", "\"size_relation\":\"equal\""), source)
        }
        val quantityOnly = base.replace("\"state\":\"not_stated\",\"quantity\":null,\"per_pack\":null",
            "\"state\":\"proposed\",\"quantity\":{\"ref\":\"n0:1\",\"value\":2,\"unit\":\"count\"},\"per_pack\":null")
            .replace("\"size_relation\":\"unknown\"", "\"size_relation\":\"different\"")
        assertThrows(IllegalArgumentException::class.java) { ShelfPreviewTransport.parsePack(quantityOnly, source) }
        assertThrows(IllegalArgumentException::class.java) {
            ShelfPreviewTransport.parsePack(base.replace("\"query\":\"milk\"", "\"query\":\"milk\",\"approved\":true"), source)
        }
    }
}
