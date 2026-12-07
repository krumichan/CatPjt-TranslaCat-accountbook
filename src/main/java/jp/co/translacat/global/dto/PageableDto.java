package jp.co.translacat.global.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jp.co.translacat.global.paging.Pagination;
import jp.co.translacat.global.utils.SortUtil;
import lombok.Getter;
import lombok.Setter;
import org.springframework.data.domain.PageRequest;

@Getter
@Setter
public class PageableDto {
    @Schema(hidden = true) private PageRequest pageRequest;
    private Pagination pagination;

    public PageableDto() {
        this.pagination = new Pagination();
        this.pageRequest = PageRequest.of(0, Integer.MAX_VALUE);
    }

    /**
     * 要求したページと並び順から、内部検索用の 0 始まりの PageRequest を組み直す。
     * ページ分割を使わない場合も並び順は適用し、先頭から最大件数の要求に切り替える。
     */
    public void setPagination(Pagination pagination) {
        this.pagination = pagination;

        // 画面の 1 始まりのページ番号を検索の 0 始まりへ変換する。ページ分割なしでは入力ページを参照しない。
        if (pagination.isPagingYn()) {
            int pageIndex = Math.max(0, pagination.getPage() - 1);
            this.pageRequest =
                    PageRequest.of(pageIndex, pagination.getPerPage(), SortUtil.getSort(pagination.getOrders()));
        } else {
            this.pageRequest = PageRequest.of(0, Integer.MAX_VALUE, SortUtil.getSort(pagination.getOrders()));
        }
    }

    @Schema(hidden = true)
    public int getPage() {
        return pageRequest.getPageNumber();
    }

    @Schema(hidden = true)
    public int getPageSize() {
        return pageRequest.getPageSize();
    }

    @Schema(hidden = true)
    public long getOffset() {
        return getPage() <= 0 ? 0 : (long) getPage() * getPageSize();
    }

    @Schema(hidden = true)
    public boolean isSorted() {
        return pageRequest.getSort().isSorted();
    }
}
