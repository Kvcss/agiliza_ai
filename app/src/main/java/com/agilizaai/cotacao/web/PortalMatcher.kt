package com.agilizaai.cotacao.web

import com.agilizaai.cotacao.data.QuoteItem

/**
 * Liga uma linha do portal a um produto da base capturada no ION.
 *
 * Quando o site informa Código Embalagem, o casamento exige igualdade completa.
 * Nenhum dígito é removido e nenhum prefixo é aceito. Código do produto e nome são
 * alternativas conservadoras apenas para linhas nas quais o site não traz o código.
 */
object PortalMatcher {

    /** Uma linha lida da tabela do portal. */
    data class Row(
        val index: Int,
        val code: String = "",
        val barcode: String = "",
        val description: String = ""
    )

    /** Sinal que resolveu a linha, exibido no relatório final. */
    enum class Signal { BARCODE, CODE, NAME }

    data class Resolution(val rowIndex: Int, val price: String, val signal: Signal)

    data class Report(
        val resolutions: List<Resolution>,
        val unmatched: List<Int> = emptyList(),
        val ambiguous: List<Int> = emptyList(),
        val conflicting: List<Int> = emptyList()
    ) {
        val matched: Int get() = resolutions.size

        fun signalCount(signal: Signal): Int = resolutions.count { it.signal == signal }
    }

    internal data class Entry(val price: String, val name: String, val barcode: String)

    class Index internal constructor(
        internal val byBarcode: Map<String, Entry>,
        internal val byCode: Map<String, Entry>,
        internal val byName: Map<String, Entry>,
        val conflictingKeys: Set<String>,
        val usableItems: Int
    ) {
        val isEmpty: Boolean get() = usableItems == 0
    }

    /**
     * Monta o índice de um prazo. Uma chave que aponta para dois preços diferentes é
     * removida: preencher qualquer um dos dois seria um chute.
     */
    fun buildIndex(items: List<QuoteItem>, conditionDays: Int): Index {
        val usable = items.mapNotNull { item ->
            val price = item.priceForWebsite(conditionDays)
            if (price.isBlank()) return@mapNotNull null
            Entry(
                price = price,
                name = normalizeName(item.description),
                barcode = item.barcode.filter(Char::isDigit)
            ) to item
        }

        val conflicts = linkedSetOf<String>()
        val byBarcode = uniqueBy(usable, conflicts, "emb") { (entry, _) ->
            entry.barcode.takeIf { it.length in FULL_CODE_LENGTHS }
        }
        val byCode = uniqueBy(usable, conflicts, "cod") { (_, item) ->
            normalizeCode(item.productCode).takeIf { it.isNotBlank() }
        }
        val byName = uniqueBy(usable, conflicts, "nome") { (entry, _) ->
            entry.name.takeIf { it.length >= MIN_NAME_LENGTH }
        }
        return Index(
            byBarcode = byBarcode,
            byCode = byCode,
            byName = byName,
            conflictingKeys = conflicts,
            usableItems = usable.size
        )
    }

    fun resolve(index: Index, rows: List<Row>): Report {
        val resolutions = mutableListOf<Resolution>()
        val unmatched = mutableListOf<Int>()
        val ambiguous = mutableListOf<Int>()
        val conflicting = mutableListOf<Int>()

        rows.forEach { row ->
            val rowBarcode = row.barcode.filter(Char::isDigit)
            val rowCode = normalizeCode(row.code)
            val rowName = normalizeName(row.description)

            if (rowBarcode.isNotEmpty() && index.conflictingKeys.contains("emb:$rowBarcode")) {
                conflicting += row.index
                return@forEach
            }

            index.byBarcode[rowBarcode]?.let {
                resolutions += Resolution(row.index, it.price, Signal.BARCODE)
                return@forEach
            }

            // Código Embalagem presente, mas diferente: não tenta nome nem outro código.
            if (rowBarcode.isNotEmpty()) {
                unmatched += row.index
                return@forEach
            }

            index.byCode[rowCode]?.takeIf { rowCode.isNotBlank() }?.let {
                // Um código igual com nome claramente diferente é coincidência de
                // numeração entre sistemas, não o mesmo produto.
                if (rowName.isBlank() || it.name.isBlank() || namesAgree(it.name, rowName)) {
                    resolutions += Resolution(row.index, it.price, Signal.CODE)
                } else {
                    ambiguous += row.index
                }
                return@forEach
            }

            index.byName[rowName]?.takeIf { rowName.length >= MIN_NAME_LENGTH }?.let {
                resolutions += Resolution(row.index, it.price, Signal.NAME)
                return@forEach
            }

            unmatched += row.index
        }

        return Report(resolutions, unmatched, ambiguous, conflicting)
    }

    private fun uniqueBy(
        source: List<Pair<Entry, QuoteItem>>,
        conflicts: MutableSet<String>,
        namespace: String,
        key: (Pair<Entry, QuoteItem>) -> String?
    ): Map<String, Entry> {
        val grouped = linkedMapOf<String, MutableList<Entry>>()
        source.forEach { candidate ->
            val resolved = key(candidate) ?: return@forEach
            grouped.getOrPut(resolved) { mutableListOf() } += candidate.first
        }
        val result = linkedMapOf<String, Entry>()
        grouped.forEach { (resolved, entries) ->
            val prices = entries.map { it.price }.distinct()
            if (prices.size == 1) {
                result[resolved] = entries.first()
            } else {
                conflicts += "$namespace:$resolved"
            }
        }
        return result
    }

    /**
     * Confirmação de nome deliberadamente tolerante a abreviações do portal
     * ("EXPOSITOR HAVAIANAS 10 GANCHOS" vs "*EXPOSITOR HAVAIANAS 10 GANCHOS(120 PARES)"),
     * mas exigente o bastante para separar dois produtos diferentes.
     */
    internal fun namesAgree(first: String, second: String): Boolean {
        if (first.isBlank() || second.isBlank()) return false
        if (first == second) return true
        val shorter = if (first.length <= second.length) first else second
        val longer = if (first.length > second.length) first else second
        if (shorter.length >= MIN_NAME_LENGTH && longer.startsWith(shorter)) return true

        val firstTokens = first.split(' ').filter { it.isNotBlank() }.toSet()
        val secondTokens = second.split(' ').filter { it.isNotBlank() }.toSet()
        if (firstTokens.isEmpty() || secondTokens.isEmpty()) return false
        val shared = firstTokens.intersect(secondTokens).size
        val union = firstTokens.union(secondTokens).size
        return shared.toDouble() / union >= MIN_TOKEN_OVERLAP
    }

    /** O ION mostra "115.967" e o portal "051435": só os dígitos são comparáveis. */
    internal fun normalizeCode(value: String): String =
        value.filter(Char::isDigit).trimStart('0')

    internal fun normalizeName(value: String): String = java.text.Normalizer
        .normalize(value.uppercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace(Regex("[^A-Z0-9]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")

    private val FULL_CODE_LENGTHS = 6..14
    private const val MIN_NAME_LENGTH = 10
    private const val MIN_TOKEN_OVERLAP = 0.62
}
