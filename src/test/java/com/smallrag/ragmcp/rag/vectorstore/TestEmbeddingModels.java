package com.smallrag.ragmcp.rag.vectorstore;

import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 测试用 EmbeddingModel：按 token 哈希生成确定性向量，可离线跑 "入库 → 检索" 流程。
 *
 * @author zjk
 */
public final class TestEmbeddingModels {

    private TestEmbeddingModels() {
    }

    public static EmbeddingModel hashing(int dimensions) {
        return new HashingEmbeddingModel(dimensions);
    }

    /**
     * 确定性哈希向量：与 {@link #hashing(int)} 同一算法，供手工构造 point 的测试使用。
     *
     * @param text       原文
     * @param dimensions 维度
     * @return 归一化向量
     */
    public static float[] hashingEmbedding(String text, int dimensions) {
        return HashingEmbeddingModel.embed(text, dimensions);
    }

    /**
     * 返回固定向量（仅用于验证维度校验等不关心语义的场景）。
     */
    public static EmbeddingModel fixed(float[] vector) {
        return new FixedVectorEmbeddingModel(vector);
    }

    private static final class FixedVectorEmbeddingModel implements EmbeddingModel {
        private final float[] vector;

        private FixedVectorEmbeddingModel(float[] vector) {
            this.vector = vector;
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<Embedding> embeddings = new ArrayList<>();
            for (int i = 0; i < request.getInstructions().size(); i++) {
                embeddings.add(new Embedding(cloneVector(), i));
            }
            return new EmbeddingResponse(embeddings);
        }

        @Override
        public float[] embed(Document document) {
            return cloneVector();
        }

        @Override
        public int dimensions() {
            return vector.length;
        }

        private float[] cloneVector() {
            return vector.clone();
        }
    }

    private static final class HashingEmbeddingModel implements EmbeddingModel {

        private final int dimensions;

        private HashingEmbeddingModel(int dimensions) {
            this.dimensions = dimensions;
        }

        @Override
        public EmbeddingResponse call(EmbeddingRequest request) {
            List<String> instructions = request.getInstructions();
            List<Embedding> embeddings = new ArrayList<>(instructions.size());
            for (int i = 0; i < instructions.size(); i++) {
                embeddings.add(new Embedding(embedText(instructions.get(i)), i));
            }
            return new EmbeddingResponse(embeddings);
        }

        @Override
        public float[] embed(Document document) {
            return embedText(document.getText());
        }

        @Override
        public int dimensions() {
            return dimensions;
        }

        private float[] embedText(String text) {
            return embed(text, dimensions);
        }

        private static float[] embed(String text, int dimensions) {
            float[] vector = new float[dimensions];
            if (text == null || text.isBlank()) {
                return vector;
            }
            for (String token : tokenize(text)) {
                if (token.length() < 2 && !isCjk(token.codePointAt(0))) {
                    continue;
                }
                int hash = token.hashCode();
                int index = Math.floorMod(hash, dimensions);
                float sign = ((hash >>> 1) & 1) == 0 ? 1f : -1f;
                vector[index] += sign;
            }
            double norm = 0d;
            for (float value : vector) {
                norm += value * value;
            }
            if (norm > 0) {
                float scale = (float) (1d / Math.sqrt(norm));
                for (int i = 0; i < vector.length; i++) {
                    vector[i] *= scale;
                }
            }
            return vector;
        }

        /**
         * 拉丁词按整词、CJK 按单字切分：中文没有空格，整段当作一个 token 会让
         * 查询与文档几乎不共享 token，排序断言退化为噪声。
         */
        private static List<String> tokenize(String text) {
            String lower = text.toLowerCase(Locale.ROOT);
            List<String> tokens = new ArrayList<>();
            StringBuilder latin = new StringBuilder();
            for (int i = 0; i < lower.length(); ) {
                int codePoint = lower.codePointAt(i);
                if (isCjk(codePoint)) {
                    flush(tokens, latin);
                    tokens.add(new String(Character.toChars(codePoint)));
                } else if (Character.isLetterOrDigit(codePoint)) {
                    latin.appendCodePoint(codePoint);
                } else {
                    flush(tokens, latin);
                }
                i += Character.charCount(codePoint);
            }
            flush(tokens, latin);
            return tokens;
        }

        private static void flush(List<String> tokens, StringBuilder latin) {
            if (latin.length() > 0) {
                tokens.add(latin.toString());
                latin.setLength(0);
            }
        }

        private static boolean isCjk(int codePoint) {
            Character.UnicodeScript script = Character.UnicodeScript.of(codePoint);
            return script == Character.UnicodeScript.HAN
                    || script == Character.UnicodeScript.HIRAGANA
                    || script == Character.UnicodeScript.KATAKANA
                    || script == Character.UnicodeScript.HANGUL;
        }
    }
}
