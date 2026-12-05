package jp.co.translacat.domain.accountbook.common;

import jp.co.translacat.domain.accountbook.analysis.dto.SpendingAnalysisDtos;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisOptions;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptAnalysisResponse;
import jp.co.translacat.infrastructure.client.ai.server.dto.AiReceiptRuntimeIdentity;
import org.springframework.web.multipart.MultipartFile;

/** レシート抽出と支出分析に使うモデルの呼び出し契約。 */
public interface AccountBookModel {
    /** 集計済みの入力を分析する。 */
    SpendingAnalysisDtos.AiResponse callSpendingAnalysis(SpendingAnalysisDtos.AiRequest request);

    /** アップロードされた画像からレシート候補を生成する。 */
    AiReceiptAnalysisResponse callReceiptAnalysis(MultipartFile file, AiReceiptAnalysisOptions options);

    /** 現在のレシート処理ランタイムの識別情報を取得する。 */
    AiReceiptRuntimeIdentity callReceiptRuntimeIdentity();
}
