package jp.co.translacat.global.utils;

import com.querydsl.core.types.OrderSpecifier;
import com.querydsl.core.types.dsl.*;
import lombok.experimental.UtilityClass;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.util.StringUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * QueryDslUtility 클래스
 * <p>
 * QueryDSL 관련 유틸리티 메서드를 제공하는 클래스입니다.
 */
@UtilityClass
@SuppressWarnings("rawtypes")
public class QueryDslUtil {
    // EntityPathBase 객체별로 필드 이름 -> ComparableExpressionBase를 캐싱
    // 매번 Reflection으로 필드를 가져오는 비용을 줄이기 위해 사용
    private final Map<EntityPathBase, Map<String, ComparableExpressionBase>> cache = new ConcurrentHashMap<>();

    /**
     * PageRequest의 Sort 정보를 기반으로 OrderSpecifier 배열을 생성합니다.
     *
     * @param pageRequest 페이지 요청 정보 (Sort 포함)
     * @param value       Q타입 EntityPathBase 객체 (예: QExample)
     * @param cls         value 객체의 클래스
     * @param <T>         EntityPathBase를 상속한 Q타입
     * @return OrderSpecifier 배열 (QueryDSL 정렬용)
     */
    public <T extends EntityPathBase> OrderSpecifier[] orders(PageRequest pageRequest, T value, Class<T> cls) {
        List<OrderSpecifier> orderSpecifiers = new ArrayList<>();
        Sort sorts = pageRequest.getSort();

        // cache에서 value(Q타입)를 키로 필드 이름 -> ComparableExpressionBase 맵 가져오기
        // 없으면 ConcurrentHashMap으로 새로 생성
        Map<String, ComparableExpressionBase> exprMap = cache.computeIfAbsent(value, k -> new ConcurrentHashMap<>());

        // 정렬 정보 순회
        for (Sort.Order order : sorts) {
            String column = order.getProperty();

            ComparableExpressionBase expressionBase = exprMap.get(column);

            // Cache에 없으면 Reflection으로 Q타입 객체에서 필드 가져오기
            if (expressionBase == null) {
                try {
                    Field field = cls.getDeclaredField(column);

                    // 조건: public, final, static이 아닌 필드만 처리
                    int mods = field.getModifiers();
                    if (!Modifier.isFinal(mods) || Modifier.isStatic(mods) || !Modifier.isPublic(mods)) {
                        continue;
                    }

                    expressionBase = (ComparableExpressionBase) field.get(value);
                    exprMap.put(column, expressionBase);
                } catch (Exception ignored) {
                    continue;
                }
            }
            orderSpecifiers.add(
                    order.getDirection() == Sort.Direction.ASC ? expressionBase.asc() : expressionBase.desc());
        }

        // OrderSpecifier 배열로 변환 후 반환
        return orderSpecifiers.toArray(new OrderSpecifier[0]);
    }

    public BooleanExpression containsIgnoreCaseIfHasText(StringPath path, String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }

        return path.containsIgnoreCase(value.trim());
    }

    public BooleanExpression eqIfHasText(StringPath path, String value) {
        if (!StringUtils.hasText(value)) {
            return null;
        }

        return path.eq(value.trim());
    }

    /**
     * 검색어의 양쪽 공백을 없앤 뒤, 유효한 필드 중 하나라도 포함하면 참인 조건을 만든다.
     * 검색어 또는 필드가 없거나 필드가 모두 null이면 null을 반환해 검색 조건을 추가하지 않는다.
     */
    public BooleanExpression anyContainsIgnoreCaseIfHasText(String value, StringPath... paths) {
        if (!StringUtils.hasText(value) || paths == null || paths.length == 0) {
            return null;
        }

        String normalizedValue = value.trim();

        BooleanExpression expression = null;

        // 실제로 조회할 수 있는 필드만 OR로 연결해 null 필드가 조회 결과에 영향을 주지 않게 한다.
        for (StringPath path : paths) {
            if (path == null) {
                continue;
            }

            BooleanExpression current = path.containsIgnoreCase(normalizedValue);
            expression = expression == null ? current : expression.or(current);
        }

        return expression;
    }

    public <T> BooleanExpression eqIfNotNull(SimpleExpression<T> path, T value) {
        if (value == null) {
            return null;
        }

        return path.eq(value);
    }

    public <T extends Comparable<?>> BooleanExpression goeIfNotNull(ComparableExpression<T> path, T value) {
        if (value == null) {
            return null;
        }

        return path.goe(value);
    }

    public <T extends Comparable<?>> BooleanExpression loeIfNotNull(ComparableExpression<T> path, T value) {
        if (value == null) {
            return null;
        }

        return path.loe(value);
    }

    public static <T extends Comparable<?>> BooleanExpression ltIfNotNull(ComparableExpression<T> path, T value) {
        if (value == null) {
            return null;
        }

        return path.lt(value);
    }

    /**
     * 입력받은 시작과 끝 값을 포함하는 범위를 만든다. 한쪽만 있으면 그 경계만 적용하고 둘 다 없으면 null을 반환한다.
     */
    public <T extends Comparable<?>> BooleanExpression betweenIfNotNull(
            ComparableExpression<T> path, T startValue, T endValue) {
        if (startValue == null && endValue == null) {
            return null;
        }

        // 양쪽 경계를 먼저 검사하고, 하나만 있을 때만 단일 비교식으로 내려간다.
        if (startValue != null && endValue != null) {
            return path.between(startValue, endValue);
        }

        if (startValue != null) {
            return path.goe(startValue);
        }

        return path.loe(endValue);
    }

    public NumberExpression<Integer> yearOf(DateExpression<LocalDate> dateExpression) {
        return Expressions.numberTemplate(Integer.class, "year({0})", dateExpression);
    }

    public NumberExpression<Integer> monthOf(DateExpression<LocalDate> dateExpression) {
        return Expressions.numberTemplate(Integer.class, "month({0})", dateExpression);
    }

    public NumberExpression<Integer> yearOf(DateTimeExpression<LocalDateTime> dateTimeExpression) {
        return Expressions.numberTemplate(Integer.class, "year({0})", dateTimeExpression);
    }

    public NumberExpression<Integer> monthOf(DateTimeExpression<LocalDateTime> dateTimeExpression) {
        return Expressions.numberTemplate(Integer.class, "month({0})", dateTimeExpression);
    }
}
