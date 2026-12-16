package com.smallrag.ragmcp.rag.chunking;

import com.smallrag.ragmcp.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * @author zjk
 */
class ChunkingSignatureTest {

    @Test
    void sameRelevantConfigProducesSameSignature() {
        RagProperties first = new RagProperties();
        RagProperties second = new RagProperties();
        second.getChunking().setAutoRechunk(false);

        assertThat(ChunkingSignature.of(first)).isEqualTo(ChunkingSignature.of(second));
    }

    @Test
    void changingStrategyOrSizeChangesSignature() {
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        String fixed = ChunkingSignature.of(properties);

        properties.setChunkSize(400);
        String smaller = ChunkingSignature.of(properties);
        assertThat(smaller).isNotEqualTo(fixed);

        properties.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        assertThat(ChunkingSignature.of(properties)).isNotEqualTo(smaller);
    }

    @Test
    void strategySpecificParametersChangeSignature() {
        RagProperties recursive = new RagProperties();
        recursive.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        String recursiveBefore = ChunkingSignature.of(recursive);
        recursive.getChunking().getRecursive().setSeparators(List.of("\n\n", "。"));
        assertThat(ChunkingSignature.of(recursive)).isNotEqualTo(recursiveBefore);

        RagProperties semantic = new RagProperties();
        semantic.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        String semanticBefore = ChunkingSignature.of(semantic);
        semantic.getChunking().getSemantic().setMinChunkChars(10);
        semantic.getChunking().getSemantic().setSimilarityThreshold(0.5);
        assertThat(ChunkingSignature.of(semantic)).isNotEqualTo(semanticBefore);

        RagProperties parentChild = new RagProperties();
        String parentChildBefore = ChunkingSignature.of(parentChild);
        parentChild.getChunking().getParentChild().setParentSize(1234);
        assertThat(ChunkingSignature.of(parentChild)).isNotEqualTo(parentChildBefore);
    }

    @Test
    void separatorOrderChangesSignature() {
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        properties.getChunking().getRecursive().setSeparators(List.of("\n\n", "。"));
        String first = ChunkingSignature.of(properties);

        properties.getChunking().getRecursive().setSeparators(List.of("。", "\n\n"));

        // 分隔符按顺序尝试，顺序不同切分结果不同：签名不能把列表当集合
        assertThat(ChunkingSignature.of(properties)).isNotEqualTo(first);
    }

    @Test
    void irrelevantParametersDoNotChangeSignature() {
        RagProperties properties = new RagProperties();
        properties.getChunking().setStrategy(ChunkingStrategy.FIXED);
        String before = ChunkingSignature.of(properties);

        properties.getChunking().getSemantic().setSimilarityThreshold(0.1);
        properties.getChunking().getSemantic().setBatchSize(8);
        properties.getChunking().getParentChild().setParentSize(999);

        assertThat(ChunkingSignature.of(properties)).isEqualTo(before);

        // SEMANTIC 分支同样刻意排除 batch-size（只影响分批，不影响切分结果）
        RagProperties semantic = new RagProperties();
        semantic.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        String semanticBefore = ChunkingSignature.of(semantic);
        semantic.getChunking().getSemantic().setBatchSize(8);
        assertThat(ChunkingSignature.of(semantic)).isEqualTo(semanticBefore);
    }

    @Test
    void defaultStrategyIsParentChild() {
        assertThat(new RagProperties().getChunking().getStrategy())
                .isEqualTo(ChunkingStrategy.PARENT_CHILD);
    }

    @Test
    void versionIsR10() {
        // 包级可见常量：直接引用，避免反射读取私有字段
        assertThat(ChunkingSignature.VERSION).isEqualTo("v0.0.6-r10");
    }

    @Test
    void collectionNamesContainingDelimitersStayDistinct() {
        RagProperties properties = new RagProperties();

        String plain = ChunkingSignature.of(properties, "coll");
        String withPipe = ChunkingSignature.of(properties, "coll|extra");
        String withUnitSeparator = ChunkingSignature.of(properties, "coll\u001fextra");

        assertThat(withPipe).isNotEqualTo(plain);
        assertThat(withUnitSeparator).isNotEqualTo(plain);
        assertThat(withPipe).isNotEqualTo(withUnitSeparator);
    }

    @Test
    void unitSeparatorInsideSeparatorElementDoesNotCollide() {
        RagProperties twoElements = new RagProperties();
        twoElements.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        twoElements.getChunking().getRecursive().setSeparators(List.of("a", "b"));

        RagProperties oneElement = new RagProperties();
        oneElement.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        oneElement.getChunking().getRecursive().setSeparators(List.of("a\u001fb"));

        assertThat(ChunkingSignature.of(oneElement)).isNotEqualTo(ChunkingSignature.of(twoElements));
    }

    @Test
    void nullAndExplicitDefaultSeparatorsProduceSameSignature() {
        // F-7-1：单一来源——直接以 RagProperties 字段真实默认值作显式默认（14 项），
        // 不再用切分器内部另一份 8 项列表冒充“默认”
        List<String> defaults = new RagProperties().getChunking().getRecursive().getSeparators();
        assertThat(ChunkingService.effectiveSeparators(null))
                .isEqualTo(defaults)
                .isSameAs(defaults);
        assertThat(ChunkingService.effectiveSeparators(List.of())).isEqualTo(defaults);

        RagProperties nullSeparators = new RagProperties();
        nullSeparators.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        nullSeparators.getChunking().getRecursive().setSeparators(null);

        RagProperties emptySeparators = new RagProperties();
        emptySeparators.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        emptySeparators.getChunking().getRecursive().setSeparators(List.of());

        RagProperties explicitDefaults = new RagProperties();
        explicitDefaults.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        explicitDefaults.getChunking().getRecursive().setSeparators(defaults);

        assertThat(ChunkingSignature.of(explicitDefaults))
                .isEqualTo(ChunkingSignature.of(nullSeparators))
                .isEqualTo(ChunkingSignature.of(emptySeparators));
    }

    @Test
    void changingTargetCollectionChangesSignature() {
        RagProperties properties = new RagProperties();

        assertThat(ChunkingSignature.of(properties, "collection_a"))
                .isNotEqualTo(ChunkingSignature.of(properties, "collection_b"));
    }

    @Test
    void semanticSignatureIncludesEmbeddingModelIdentity() {
        RagProperties first = new RagProperties();
        first.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        first.getEmbedding().setModel("model-a");

        RagProperties second = new RagProperties();
        second.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        second.getEmbedding().setModel("model-b");

        assertThat(ChunkingSignature.of(first)).isNotEqualTo(ChunkingSignature.of(second));
    }

    @Test
    void semanticSignatureIncludesEndpoint() {
        RagProperties first = new RagProperties();
        first.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        first.getEmbedding().setBaseUrl("https://endpoint-a.example/v1");

        RagProperties second = new RagProperties();
        second.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        second.getEmbedding().setBaseUrl("https://endpoint-b.example/v1");

        assertThat(ChunkingSignature.of(first)).isNotEqualTo(ChunkingSignature.of(second));
    }

    @Test
    void semanticSignatureTreatsBlankEndpointAsEmpty() {
        RagProperties nullEndpoint = new RagProperties();
        nullEndpoint.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        nullEndpoint.getEmbedding().setBaseUrl(null);

        RagProperties blankEndpoint = new RagProperties();
        blankEndpoint.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        blankEndpoint.getEmbedding().setBaseUrl("   ");

        assertThat(ChunkingSignature.of(nullEndpoint)).isEqualTo(ChunkingSignature.of(blankEndpoint));
    }

    @Test
    void semanticSignatureNormalizesTrailingSlashInEndpoint() {
        RagProperties plain = new RagProperties();
        plain.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        plain.getEmbedding().setBaseUrl("https://endpoint.example/v1");

        RagProperties trailing = new RagProperties();
        trailing.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        trailing.getEmbedding().setBaseUrl("https://endpoint.example/v1///");

        assertThat(ChunkingSignature.of(trailing)).isEqualTo(ChunkingSignature.of(plain));
    }

    @Test
    void semanticSignatureNormalizesEndpointHostCase() {
        RagProperties upper = new RagProperties();
        upper.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        upper.getEmbedding().setBaseUrl("https://Endpoint.Example/V1");

        RagProperties lower = new RagProperties();
        lower.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        lower.getEmbedding().setBaseUrl("https://endpoint.example/V1");

        // host 大小写不敏感、path 大小写敏感：只有 host 差异被归一化
        assertThat(ChunkingSignature.of(upper)).isEqualTo(ChunkingSignature.of(lower));
    }

    @Test
    void nonSemanticSignatureIgnoresEndpoint() {
        RagProperties first = new RagProperties();
        first.getEmbedding().setBaseUrl("https://endpoint-a.example/v1");

        RagProperties second = new RagProperties();
        second.getEmbedding().setBaseUrl("https://endpoint-b.example/v1");

        assertThat(ChunkingSignature.of(first)).isEqualTo(ChunkingSignature.of(second));
    }

    @Test
    void nonSemanticSignatureIgnoresEmbeddingModelIdentity() {
        RagProperties first = new RagProperties();
        first.getEmbedding().setModel("model-a");

        RagProperties second = new RagProperties();
        second.getEmbedding().setModel("model-b");

        assertThat(first.getChunking().getStrategy()).isEqualTo(ChunkingStrategy.PARENT_CHILD);
        assertThat(ChunkingSignature.of(first)).isEqualTo(ChunkingSignature.of(second));
    }

    @Test
    void explicitDefaultsProduceSameSignatureAsNullDefaults() {
        RagProperties implicit = new RagProperties();
        implicit.getChunking().setStrategy(null);
        implicit.getChunking().getMarkdown().setHeadingSeparator(null);

        RagProperties explicit = new RagProperties();
        explicit.getChunking().setStrategy(ChunkingStrategy.PARENT_CHILD);
        explicit.getChunking().getMarkdown().setHeadingSeparator(" > ");

        assertThat(ChunkingSignature.of(explicit)).isEqualTo(ChunkingSignature.of(implicit));
    }

    @Test
    void semanticExplicitDefaultsProduceSameSignatureAsNullDefaults() {
        RagProperties implicit = new RagProperties();
        implicit.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        implicit.getChunking().getSemantic().setMaxChunkChars(0);
        implicit.getChunking().getMarkdown().setHeadingSeparator(null);

        RagProperties explicit = new RagProperties();
        explicit.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        explicit.getChunking().getSemantic().setMaxChunkChars(implicit.getChunkSize());
        explicit.getChunking().getMarkdown().setHeadingSeparator(" > ");

        assertThat(ChunkingSignature.of(explicit)).isEqualTo(ChunkingSignature.of(implicit));
    }

    @Test
    void blankHeadingSeparatorMatchesNullAndExplicitDefault() {
        RagProperties nullSeparator = new RagProperties();
        nullSeparator.getChunking().getMarkdown().setHeadingSeparator(null);

        RagProperties blankSeparator = new RagProperties();
        blankSeparator.getChunking().getMarkdown().setHeadingSeparator("   ");

        RagProperties explicitDefault = new RagProperties();
        explicitDefault.getChunking().getMarkdown().setHeadingSeparator(" > ");

        assertThat(ChunkingSignature.of(blankSeparator))
                .isEqualTo(ChunkingSignature.of(nullSeparator))
                .isEqualTo(ChunkingSignature.of(explicitDefault));
    }

    @Test
    void semanticMaxChunkCharsUsesNormalizedChunkSizeWhenUnset() {
        // 实际切分把 max 归一化到至少 1（ChunkWindow.normalizeSize），签名必须镜像同一有效值
        RagProperties implicit = new RagProperties();
        implicit.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        implicit.setChunkSize(0);

        RagProperties explicit = new RagProperties();
        explicit.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        explicit.setChunkSize(0);
        explicit.getChunking().getSemantic().setMaxChunkChars(1);

        assertThat(ChunkingSignature.of(explicit)).isEqualTo(ChunkingSignature.of(implicit));
    }

    @Test
    void parentChildWindowIsNormalizedInSignature() {
        RagProperties raw = new RagProperties();
        raw.getChunking().getParentChild().setParentSize(0);
        raw.getChunking().getParentChild().setParentOverlap(-5);
        raw.getChunking().getParentChild().setChildSize(0);
        raw.getChunking().getParentChild().setChildOverlap(9999);

        RagProperties normalized = new RagProperties();
        normalized.getChunking().getParentChild().setParentSize(1);
        normalized.getChunking().getParentChild().setParentOverlap(0);
        normalized.getChunking().getParentChild().setChildSize(1);
        normalized.getChunking().getParentChild().setChildOverlap(0);

        assertThat(ChunkingSignature.of(normalized)).isEqualTo(ChunkingSignature.of(raw));
    }

    @Test
    void changingMarkdownHeadingSeparatorChangesSignature() {
        RagProperties properties = new RagProperties();
        // semantic 混合化后同样受标题分隔符影响
        properties.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        String before = ChunkingSignature.of(properties);

        properties.getChunking().getMarkdown().setHeadingSeparator(" / ");

        assertThat(ChunkingSignature.of(properties)).isNotEqualTo(before);
    }

    @Test
    void fixedWindowIsNormalizedInSignature() {
        RagProperties raw = new RagProperties();
        raw.getChunking().setStrategy(ChunkingStrategy.FIXED);
        raw.setChunkSize(0);
        raw.setChunkOverlap(-5);

        RagProperties normalized = new RagProperties();
        normalized.getChunking().setStrategy(ChunkingStrategy.FIXED);
        normalized.setChunkSize(1);
        normalized.setChunkOverlap(0);

        // 实际切分归一化到 size>=1、overlap>=0，签名必须镜像同一有效值
        assertThat(ChunkingSignature.of(raw)).isEqualTo(ChunkingSignature.of(normalized));
    }

    @Test
    void recursiveOverlapFallsBackToSizeTenthInSignature() {
        RagProperties raw = new RagProperties();
        raw.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        raw.setChunkSize(10);
        raw.setChunkOverlap(9999);

        RagProperties normalized = new RagProperties();
        normalized.getChunking().setStrategy(ChunkingStrategy.RECURSIVE);
        normalized.setChunkSize(10);
        normalized.setChunkOverlap(1);

        assertThat(ChunkingSignature.of(raw)).isEqualTo(ChunkingSignature.of(normalized));
    }

    @Test
    void semanticMinIsClampedToMaxInSignature() {
        RagProperties raw = new RagProperties();
        raw.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        raw.getChunking().getSemantic().setMaxChunkChars(500);
        raw.getChunking().getSemantic().setMinChunkChars(10_000);

        RagProperties clamped = new RagProperties();
        clamped.getChunking().setStrategy(ChunkingStrategy.SEMANTIC);
        clamped.getChunking().getSemantic().setMaxChunkChars(500);
        clamped.getChunking().getSemantic().setMinChunkChars(500);

        assertThat(ChunkingSignature.of(raw)).isEqualTo(ChunkingSignature.of(clamped));
    }
}
