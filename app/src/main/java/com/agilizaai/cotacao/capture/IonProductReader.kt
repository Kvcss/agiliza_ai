package com.agilizaai.cotacao.capture

import com.agilizaai.cotacao.data.QuoteItem
import com.agilizaai.cotacao.data.isConjuntoUnit
import com.agilizaai.cotacao.data.toBrazilianDecimalOrNull
import java.security.MessageDigest
import kotlin.math.abs

/** Reads the actual views exposed by ION Vendas 1.26.x. */
object IonProductReader {
    private const val ID_CODE = "textViewCodigoProduto"
    private const val ID_DESCRIPTION = "textViewDescricao"
    private const val ID_BARCODE = "textViewCodigoBarras"
    private const val ID_UNIT = "textViewUnidade"
    private const val ID_PRICE = "textViewPrecoTabela"
    private const val ID_PACKAGING = "textViewEmbalagem"
    private const val ID_STOCK = "textViewEstoque"

    private const val ID_DETAIL_DESCRIPTION = "textViewProduto"
    private const val ID_DETAIL_PRICE = "textViewProdutoPrecoTabela"
    private const val ID_DETAIL_CASE = "textViewQtUnitCX"
    private const val ID_DETAIL_UNIT = "textViewProdutoUN"
    private const val ID_DETAIL_STOCK = "textViewProdutoEstoque"

    // The product list in ION Vendas 1.26.7 uses a reusable/custom row layout
    // instead of the descriptive IDs used by some other 1.26.x builds.
    private const val ID_GENERIC_TOP = "textViewRowCustom1"
    private const val ID_GENERIC_LABEL = "textViewRowCustom"
    private const val ID_GENERIC_VALUE = "textViewRowCustom3"
    private val GENERIC_PRODUCT_CODE = Regex("^[0-9][0-9.\\-]*$")

    data class ListProduct(
        val productCode: String,
        val description: String,
        val barcode: String,
        val barcodeTruncated: Boolean = false,
        val unit: String,
        val packaging: String,
        val unitPrice: String,
        val stock: String,
        val centerY: Int,
        val rawCells: List<String>
    ) {
        val stableKey: String
            get() = variantIdentity(
                productCode = productCode,
                barcode = barcode,
                barcodeTruncated = barcodeTruncated,
                description = description,
                packaging = packaging,
                unitsPerCase = parseUnitsPerCase(packaging)
            ).stableKey

        /**
         * `Und: CJ` já aparece na própria lista. Reconhecer aqui evita abrir o detalhe
         * de um produto que seria descartado, economizando milhares de toques.
         */
        val isConjunto: Boolean get() = isConjuntoUnit(unit) || isConjuntoUnit(packaging)

        /** A captura comercial aceita somente linhas cuja unidade de venda é caixa. */
        val isCaseUnit: Boolean get() = IonProductReader.isCaseUnit(unit)
    }

    /**
     * Identity of one sellable ION variant. Product code alone is not unique: ION can expose
     * the same code more than once for different Cód. Emb./Emb./Cx Unit values.
     */
    internal data class VariantIdentity(
        val productCode: String,
        val barcode: String,
        val barcodeTruncated: Boolean,
        val description: String,
        val packaging: String,
        val unitsPerCase: String
    ) {
        val stableKey: String
            get() = listOf(
                "variant-v2",
                "code=$productCode",
                "barcode=${if (barcodeTruncated) "prefix:" else "full:"}$barcode",
                "pack=$packaging",
                "units=$unitsPerCase",
                "name=$description"
            ).joinToString("|")

        /** Missing/truncated fields are compatible only as a fallback; the service merges such
         * a candidate only when there is exactly one compatible captured variant. */
        fun isCompatibleWith(other: VariantIdentity): Boolean {
            if (productCode.isNotBlank() && other.productCode.isNotBlank() && productCode != other.productCode) {
                return false
            }
            if (!barcodeCompatible(other)) return false
            if (!valueCompatible(packaging, other.packaging)) return false
            if (!valueCompatible(unitsPerCase, other.unitsPerCase)) return false
            if (!descriptionCompatible(description, other.description)) return false

            return (productCode.isNotBlank() && productCode == other.productCode) ||
                (barcode.isNotBlank() && other.barcode.isNotBlank() && barcodeCompatible(other)) ||
                (productCode.isBlank() && other.productCode.isBlank() &&
                    barcode.isBlank() && other.barcode.isBlank() &&
                    description.isNotBlank() && descriptionCompatible(description, other.description))
        }

        fun mergedWith(other: VariantIdentity): VariantIdentity {
            val useOtherBarcode = barcode.isBlank() ||
                (barcodeTruncated && !other.barcodeTruncated && other.barcode.startsWith(barcode))
            return copy(
                productCode = productCode.ifBlank { other.productCode },
                barcode = if (useOtherBarcode) other.barcode else barcode,
                barcodeTruncated = if (useOtherBarcode) other.barcodeTruncated else barcodeTruncated,
                description = if (other.description.length > description.length) other.description else description,
                packaging = packaging.ifBlank { other.packaging },
                unitsPerCase = unitsPerCase.ifBlank { other.unitsPerCase }
            )
        }

        private fun barcodeCompatible(other: VariantIdentity): Boolean {
            if (barcode.isBlank() || other.barcode.isBlank()) return true
            if (barcode == other.barcode) return true
            return (barcodeTruncated && other.barcode.startsWith(barcode)) ||
                (other.barcodeTruncated && barcode.startsWith(other.barcode))
        }

        private fun valueCompatible(first: String, second: String): Boolean =
            first.isBlank() || second.isBlank() || first == second

        private fun descriptionCompatible(first: String, second: String): Boolean {
            if (first.isBlank() || second.isBlank() || first == second) return true
            val shorter = if (first.length <= second.length) first else second
            val longer = if (first.length > second.length) first else second
            return shorter.length >= MIN_DESCRIPTION_PREFIX && longer.startsWith(shorter)
        }
    }

    fun readList(nodes: List<NodeSnapshot>): List<ListProduct> {
        val codes = nodes.filter { it.hasId(ID_CODE) && it.text.isNotBlank() }.sortedBy { it.centerY }
        if (codes.isEmpty()) return readGenericList(nodes)
        return codes.mapIndexedNotNull { index, codeNode ->
            val previous = codes.getOrNull(index - 1)
            val next = codes.getOrNull(index + 1)
            val top = previous?.let { (it.centerY + codeNode.centerY) / 2 } ?: codeNode.top - 100
            val bottom = next?.let { (it.centerY + codeNode.centerY) / 2 } ?: codeNode.bottom + 220
            val card = nodes.filter { it.centerY in top until bottom }
            val description = card.value(ID_DESCRIPTION)
            val price = card.value(ID_PRICE).toBrazilianDecimalOrNull()?.toPlainString().orEmpty()
            val rawBarcode = card.value(ID_BARCODE)
            if (description.isBlank() || price.isBlank()) return@mapIndexedNotNull null
            ListProduct(
                productCode = codeNode.text.trim(),
                description = description,
                barcode = rawBarcode.filter(Char::isDigit),
                barcodeTruncated = isTruncated(rawBarcode),
                unit = card.value(ID_UNIT),
                packaging = card.value(ID_PACKAGING),
                unitPrice = price,
                stock = card.value(ID_STOCK),
                centerY = codeNode.centerY,
                rawCells = card.map { it.text }.filter { it.isNotBlank() }.distinct()
            )
        }.distinctBy { it.stableKey }
    }

    private fun readGenericList(nodes: List<NodeSnapshot>): List<ListProduct> {
        val codes = nodes
            .filter { it.hasId(ID_GENERIC_TOP) && GENERIC_PRODUCT_CODE.matches(it.text.trim()) }
            .sortedBy { it.centerY }
        if (codes.isEmpty()) return emptyList()

        return codes.mapIndexedNotNull { index, codeNode ->
            val next = codes.getOrNull(index + 1)
            // The code is close to the top of each tall custom card. A midpoint
            // would cut off its Emb./Preço rows, so start/end relative to the
            // next product code instead.
            val top = codeNode.centerY - 100
            val bottom = next?.let { it.centerY - 100 } ?: codeNode.centerY + 400
            val card = nodes.filter { it.centerY in top until bottom }
            val description = card.asSequence()
                .filter { it.hasId(ID_GENERIC_TOP) && it !== codeNode }
                .filterNot { GENERIC_PRODUCT_CODE.matches(it.text.trim()) }
                .minByOrNull { abs(it.centerY - codeNode.centerY) }
                ?.text
                ?.trim()
                .orEmpty()
            val price = card.genericValueAfterLabel("PRECO")
                .toBrazilianDecimalOrNull()
                ?.toPlainString()
                .orEmpty()
            val rawBarcode = card.genericValueAfterLabel("COD EMB")
            if (description.isBlank() || price.isBlank()) return@mapIndexedNotNull null

            ListProduct(
                productCode = codeNode.text.trim(),
                description = description,
                barcode = rawBarcode.filter(Char::isDigit),
                barcodeTruncated = isTruncated(rawBarcode),
                unit = card.genericValueAfterLabel("UND"),
                packaging = card.genericValueAfterLabel("EMB"),
                unitPrice = price,
                stock = card.genericValueAfterLabel("EST"),
                centerY = codeNode.centerY,
                rawCells = card.map { it.text }.filter { it.isNotBlank() }.distinct()
            )
        }.distinctBy { it.stableKey }
    }

    fun readDetail(
        nodes: List<NodeSnapshot>,
        listProduct: ListProduct,
        conditionDays: Int,
        sourcePackage: String,
        capturedAt: Long = System.currentTimeMillis()
    ): QuoteItem? {
        val casePrice = nodes.value(ID_DETAIL_PRICE)
            .ifBlank { nodes.value(ID_PRICE) }
            .toBrazilianDecimalOrNull()
            ?.toPlainString()
            .orEmpty()

        val code = nodes.value(ID_CODE).ifBlank { listProduct.productCode }
        val description = nodes.value(ID_DETAIL_DESCRIPTION)
            .ifBlank { nodes.value(ID_DESCRIPTION) }
            .ifBlank { listProduct.description }
        if (code.isBlank() || description.isBlank()) return null

        val caseText = nodes.value(ID_DETAIL_CASE)
        val unitsPerCase = parseUnitsPerCase(caseText)
            .ifBlank { parseUnitsPerCase(listProduct.packaging) }
        val packaging = nodes.value(ID_PACKAGING).ifBlank { listProduct.packaging }
        val salesUnit = nodes.value(ID_DETAIL_UNIT).ifBlank { listProduct.unit }
        // O detalhe do produto mostra o EAN inteiro. Na lista ele vem cortado com
        // reticências ("006192058019…"), o que impede o portal de casar o produto.
        val detailBarcode = resolveDetailBarcode(nodes)
        val barcode = mergeBarcode(listProduct, detailBarcode)
        val barcodeTruncated = barcode.isNotBlank() && barcode == listProduct.barcode &&
            listProduct.barcodeTruncated && detailBarcode.isBlank()
        // A base e o portal usam exclusivamente o Preço unitário mostrado na lista.
        // O valor total exibido no detalhe nunca pode substituir esse preço. A divisão
        // abaixo existe apenas como contingência para versões do ION que não exponham
        // o preço da lista (o leitor atual normalmente já exige esse campo).
        val derivedUnitPrice = casePrice.toBrazilianDecimalOrNull()?.let { total ->
            unitsPerCase.toBrazilianDecimalOrNull()
                ?.takeIf { it > java.math.BigDecimal.ZERO }
                ?.let { units -> total.divide(units, 6, java.math.RoundingMode.HALF_UP) }
        }
        val normalizedUnitPrice = listProduct.unitPrice.toBrazilianDecimalOrNull()
            ?.stripTrailingZeros()
            ?.toPlainString()
            ?: derivedUnitPrice?.stripTrailingZeros()?.toPlainString().orEmpty()
        if (normalizedUnitPrice.isBlank()) return null
        // The detail value is authoritative. The list value is only a fallback for ION
        // builds that do not expose textViewProdutoEstoque in the accessibility tree.
        val rawStock = nodes.value(ID_DETAIL_STOCK).ifBlank { listProduct.stock }
        val stock = rawStock.toBrazilianDecimalOrNull()
            ?.stripTrailingZeros()
            ?.toPlainString()
            .orEmpty()
        val raw = (listProduct.rawCells + nodes.map { it.text }).filter { it.isNotBlank() }.distinct()
        val identity = variantIdentity(
            productCode = code,
            barcode = barcode,
            barcodeTruncated = barcodeTruncated,
            description = description,
            packaging = packaging,
            unitsPerCase = unitsPerCase
        )
        val id = sha256(identity.stableKey)
        return QuoteItem(
            id = id,
            capturedAt = capturedAt,
            conditionDays = conditionDays,
            sourcePackage = sourcePackage,
            productCode = code,
            barcode = barcode,
            description = description,
            packaging = packaging,
            quantity = unitsPerCase,
            unitPrice = normalizedUnitPrice,
            rawCells = raw + listOfNotNull(
                nodes.value(ID_DETAIL_UNIT).takeIf { it.isNotBlank() }?.let { "Unidade: $it" },
                nodes.value(ID_DETAIL_STOCK).takeIf { it.isNotBlank() }?.let { "Estoque: $it" },
                caseText.takeIf { it.isNotBlank() }?.let { "Cx Unit/Tot: $it" }
            ),
            pricesByDays = mapOf(conditionDays to normalizedUnitPrice),
            unitsPerCase = unitsPerCase,
            stock = stock,
            // Não persiste preço de caixa: a captura guarda somente o preço unitário.
            casePricesByDays = emptyMap(),
            salesUnit = salesUnit
        )
    }

    fun isProductList(nodes: List<NodeSnapshot>): Boolean =
        nodes.none { it.hasId(ID_DETAIL_PRICE) } && readList(nodes).isNotEmpty()

    /**
     * A janela de alerta do ION mantém a lista que está atrás dela exposta na árvore
     * de acessibilidade. Por isso, encontrar linhas não basta para concluir que já é
     * seguro clicar no próximo produto: o modal também precisa ter desaparecido.
     */
    fun isUnobstructedProductList(nodes: List<NodeSnapshot>): Boolean =
        !isUnavailableProductAlert(nodes) && isProductList(nodes)

    fun isProductDetail(nodes: List<NodeSnapshot>): Boolean =
        nodes.any { it.hasId(ID_DETAIL_PRICE) } || nodes.any { it.hasId(ID_DETAIL_CASE) }

    /** A tela aberta por Mais opções > Dados adicionais. */
    fun isAdditionalData(nodes: List<NodeSnapshot>): Boolean =
        nodes.any { normalizeName(it.text) == "DADOS ADICIONAIS" } &&
            nodes.any { normalizeName(it.text).startsWith("CODIGO EMBALAGEM") }

    /** O item do menu, antes de a tela de dados adicionais ser aberta. */
    fun hasAdditionalDataMenuItem(nodes: List<NodeSnapshot>): Boolean =
        !isAdditionalData(nodes) && nodes.any { normalizeName(it.text) == "DADOS ADICIONAIS" }

    /**
     * Lê somente Código Embalagem. Código Embalagem Master é deliberadamente ignorado.
     * Aceita tanto label/valor em nós separados quanto os dois no mesmo nó.
     */
    fun readAdditionalPackagingCode(nodes: List<NodeSnapshot>): String {
        nodes.asSequence()
            .map { normalizeName(it.text) }
            .mapNotNull { ADDITIONAL_PACKAGING_CODE.find(it)?.groupValues?.getOrNull(1) }
            .firstOrNull()
            ?.let { return it }

        val label = nodes.firstOrNull { normalizeName(it.text) == "CODIGO EMBALAGEM" }
            ?: return ""
        val nextLabelTop = nodes.asSequence()
            .filter { it.top > label.top }
            .filter { normalizeName(it.text).startsWith("CODIGO EMBALAGEM MASTER") }
            .minOfOrNull { it.top }
            ?: Int.MAX_VALUE
        return nodes.asSequence()
            .filter { it !== label }
            .filter { it.top >= label.bottom - 8 && it.top < nextLabelTop }
            .sortedWith(compareBy<NodeSnapshot> { it.top }.thenBy { it.left })
            .map { it.text.filter(Char::isDigit) }
            .firstOrNull { it.length in PACKAGING_CODE_LENGTHS }
            .orEmpty()
    }

    /** Substitui qualquer EAN/master da lista pelo Código Embalagem oficial. */
    fun withPackagingCode(item: QuoteItem, packagingCode: String): QuoteItem {
        val digits = packagingCode.filter(Char::isDigit)
        require(digits.length in PACKAGING_CODE_LENGTHS) { "Código Embalagem inválido" }
        val identity = variantIdentity(
            productCode = item.productCode,
            barcode = digits,
            barcodeTruncated = false,
            description = item.description,
            packaging = item.packaging,
            unitsPerCase = item.unitsPerCase
        )
        return item.copy(
            id = sha256(identity.stableKey),
            barcode = digits,
            rawCells = (item.rawCells + "Código Embalagem: $digits").distinct()
        )
    }

    /** Alerta do ION para produtos bloqueados ou indisponíveis para venda. */
    fun isUnavailableProductAlert(nodes: List<NodeSnapshot>): Boolean {
        val text = normalizeName(nodes.joinToString(" ") { it.text })
        return text.contains("ALGO DEU ERRADO AO CARREGAR O PRODUTO") &&
            (text.contains("RESTRICOES DE VENDA") || text.contains("IMPEDINDO A VENDA"))
    }

    fun isCaseUnit(value: String): Boolean = normalizeName(value) == "CX"

    /**
     * Chave de retomada de um produto.
     *
     * Usa só o que a lista e o detalhe expõem exatamente igual: código, nome e
     * embalagem. O EAN sai porque a lista o mostra cortado, e a quantidade por caixa
     * sai porque a lista a deriva da embalagem enquanto o detalhe a lê do campo
     * próprio. Serve para reconhecer, ao retomar, um produto que já tem preço salvo
     * neste prazo — sem precisar abri-lo de novo.
     */
    internal fun resumeKey(productCode: String, description: String, packaging: String): String =
        listOf(
            normalizeIdentifier(productCode),
            normalizeName(description),
            normalizeVariantValue(packaging)
        ).joinToString("|")

    internal fun resumeKey(product: ListProduct): String =
        resumeKey(product.productCode, product.description, product.packaging)

    internal fun resumeKey(item: QuoteItem): String =
        resumeKey(item.productCode, item.description, item.packaging)

    internal fun variantIdentity(listProduct: ListProduct, item: QuoteItem): VariantIdentity =
        variantIdentity(
            productCode = item.productCode.ifBlank { listProduct.productCode },
            barcode = item.barcode.ifBlank { listProduct.barcode },
            barcodeTruncated = listProduct.barcodeTruncated,
            description = item.description.ifBlank { listProduct.description },
            packaging = item.packaging.ifBlank { listProduct.packaging },
            unitsPerCase = item.unitsPerCase.ifBlank { parseUnitsPerCase(listProduct.packaging) }
        )

    internal fun variantIdentity(
        productCode: String,
        barcode: String,
        barcodeTruncated: Boolean,
        description: String,
        packaging: String,
        unitsPerCase: String
    ): VariantIdentity = VariantIdentity(
        productCode = normalizeIdentifier(productCode),
        barcode = barcode.filter(Char::isDigit),
        barcodeTruncated = barcodeTruncated,
        description = normalizeName(description),
        packaging = normalizeVariantValue(packaging),
        unitsPerCase = normalizeVariantValue(unitsPerCase)
    )

    /**
     * Procura o EAN completo na tela de detalhe. Além do campo dedicado, aceita
     * qualquer texto rotulado como código de barras/EAN desde que não esteja cortado.
     */
    private fun resolveDetailBarcode(nodes: List<NodeSnapshot>): String {
        val dedicated = nodes.value(ID_BARCODE)
        if (dedicated.isNotBlank() && !isTruncated(dedicated)) {
            dedicated.filter(Char::isDigit).takeIf { it.length in EAN_LENGTHS }?.let { return it }
        }
        val labelled = nodes.asSequence()
            .filterNot { isTruncated(it.text) }
            .filter { BARCODE_LABEL.containsMatchIn(it.text) }
            .mapNotNull { BARCODE_LABEL.find(it.text)?.groupValues?.getOrNull(1) }
            .map { it.filter(Char::isDigit) }
            .firstOrNull { it.length in EAN_LENGTHS }
        return labelled.orEmpty()
    }

    /**
     * Prefere sempre o código mais confiável: um EAN completo do detalhe substitui o
     * prefixo lido na lista, mas um valor divergente nunca sobrescreve o original.
     */
    private fun mergeBarcode(listProduct: ListProduct, detailBarcode: String): String {
        val fromList = listProduct.barcode
        if (detailBarcode.isBlank()) return fromList
        if (fromList.isBlank()) return detailBarcode
        if (detailBarcode == fromList) return fromList
        // Só troca quando o detalhe é uma continuação do que a lista mostrou cortado.
        return if (listProduct.barcodeTruncated && detailBarcode.startsWith(fromList)) {
            detailBarcode
        } else {
            fromList
        }
    }

    private fun List<NodeSnapshot>.value(idSuffix: String): String = asSequence()
        .filter { it.hasId(idSuffix) }
        .map { it.text.trim() }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()

    private fun List<NodeSnapshot>.genericValueAfterLabel(label: String): String {
        val labelNode = firstOrNull {
            it.hasId(ID_GENERIC_LABEL) && normalizeName(it.text).startsWith(label)
        } ?: return ""
        return asSequence()
            .filter { it.hasId(ID_GENERIC_VALUE) }
            .filter { abs(it.centerY - labelNode.centerY) <= 12 }
            .filter { it.left >= labelNode.right - 8 }
            .minByOrNull { it.left }
            ?.text
            ?.trim()
            .orEmpty()
    }

    private fun NodeSnapshot.hasId(suffix: String): Boolean =
        viewId == suffix || viewId.endsWith(":id/$suffix") || viewId.endsWith("/$suffix")

    private fun parseUnitsPerCase(value: String): String {
        val first = value.substringBefore('/').trim()
        val explicit = Regex("(?:CX|CAIXA|EMB)[^0-9]*([0-9]+(?:[,.][0-9]+)?)", RegexOption.IGNORE_CASE)
            .find(value)?.groupValues?.getOrNull(1)
        return (explicit ?: first)
            .toBrazilianDecimalOrNull()
            ?.stripTrailingZeros()
            ?.toPlainString()
            .orEmpty()
    }

    private fun normalizeIdentifier(value: String): String = normalizeName(value).replace(" ", "")

    private fun normalizeVariantValue(value: String): String = value.toBrazilianDecimalOrNull()
        ?.stripTrailingZeros()
        ?.toPlainString()
        ?: normalizeName(value)

    private fun isTruncated(value: String): Boolean =
        value.contains("...") || value.contains('\u2026')

    internal fun normalizeName(value: String): String = java.text.Normalizer
        .normalize(value.uppercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^A-Z0-9]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    /**
     * Token curto e estável de uma chave de produto. A retomada guarda milhares
     * desses tokens em disco; o texto completo da chave deixaria o arquivo grande
     * demais para ser regravado a cada lote.
     */
    internal fun shortHash(value: String): String = sha256(value)

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .take(12)
        .joinToString("") { "%02x".format(it) }

    private const val MIN_DESCRIPTION_PREFIX = 12
    private val EAN_LENGTHS = 8..14
    private val PACKAGING_CODE_LENGTHS = 6..14
    private val ADDITIONAL_PACKAGING_CODE = Regex("^CODIGO EMBALAGEM ([0-9]{6,14})$")
    private val BARCODE_LABEL = Regex(
        "(?:COD(?:IGO)?\\.?\\s*(?:DE\\s*)?BARRAS?|C[OÓ]D\\.?\\s*E(?:MB)?\\.?|EAN)\\s*:?\\s*([0-9][0-9\\s.\\-]*)",
        RegexOption.IGNORE_CASE
    )
}
