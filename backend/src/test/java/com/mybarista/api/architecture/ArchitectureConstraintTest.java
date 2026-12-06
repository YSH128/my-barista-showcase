package com.mybarista.api.architecture;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import org.springframework.data.repository.Repository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;
import java.util.stream.Collectors;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

@AnalyzeClasses(
    packages = "com.mybarista.api",
    importOptions = {ImportOption.DoNotIncludeTests.class}
)
class ArchitectureConstraintTest {

    // 1. 계층 침범 차단: Controller는 Repository를 직접 의존할 수 없음
    @ArchTest
    static final ArchRule controllers_should_not_depend_on_repositories =
        noClasses()
            .that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..repository..")
            .because("Controller는 Service/Facade에만 위임해야 하며 Repository를 직접 참조할 수 없습니다.");

    // 2. Entity 직접 반환 차단: @RestController 메서드의 반환 타입에 @Entity 노출 금지
    @ArchTest
    static final ArchRule controllers_should_not_return_entities_directly =
        methods()
            .that().areDeclaredInClassesThat().areAnnotatedWith(RestController.class)
            .and().arePublic()
            .should(notReturnEntityTypes())
            .because("Entity 객체를 API 응답으로 직접 노출할 수 없으며 반드시 DTO(record 등)로 변환해야 합니다.");

    // 3. Entity 내 무분별한 Setter 금지 (단, @ManyToOne/@OneToOne 부모 양방향 연관관계 편의 메서드는 허용)
    @ArchTest
    static final ArchRule entities_should_not_expose_arbitrary_setters =
        methods()
            .that().areDeclaredInClassesThat().areAnnotatedWith(Entity.class)
            .and().haveNameMatching("set[A-Z].*")
            .should(onlyBeParentAssociationSetter())
            .because("Entity는 무분별한 @Setter 대신 비즈니스 의도가 담긴 도메인 메서드를 사용해야 합니다.");

    // 4-A. Repository를 주입받는 일반 @Service(*Facade 제외)는 반드시 @Transactional 선언
    @ArchTest
    static final ArchRule repository_using_services_must_declare_transactional =
        classes()
            .that().areAnnotatedWith(Service.class)
            .and().haveSimpleNameNotEndingWith("Facade")
            .and(dependOnSpringDataOrCustomRepository())
            .should().beAnnotatedWith(Transactional.class)
            .orShould(haveTransactionalAnnotatedMethods())
            .because("OSIV가 비활성화되어 있으므로 DB 작업을 수행하는 Service는 트랜잭션 경계(@Transactional)를 명시해야 합니다.");

    // 4-B1. 외부 I/O 분리용 *Facade 클래스는 클래스 레벨과 메서드 레벨 모두 @Transactional 선언 금지
    @ArchTest
    static final ArchRule facades_should_not_declare_transactional_on_class_or_methods =
        classes()
            .that().haveSimpleNameEndingWith("Facade")
            .should(notDeclareTransactionalAnywhere())
            .because("Facade(BeanExtractionFacade, UserProfileFacade 등)는 외부 HTTP/AI/스토리지 I/O 동안 DB 커넥션을 점유하지 않도록 클래스·메서드 어디에도 @Transactional을 선언하지 않아야 합니다.");

    // 4-B2. 외부 I/O 분리용 *Facade 클래스는 Repository를 직접 의존하지 않고 하위 Service에 위임해야 함 (독립 규칙)
    @ArchTest
    static final ArchRule facades_should_not_depend_on_repositories =
        noClasses()
            .that().haveSimpleNameEndingWith("Facade")
            .should().dependOnClassesThat().resideInAPackage("..repository..")
            .because("Facade는 트랜잭션 경계를 관리하는 하위 Service에 DB 작업을 위임해야 하며 Repository를 직접 참조할 수 없습니다.");

    // 5. Entity의 모든 Enum 필드는 @Enumerated(EnumType.STRING) 강제
    @ArchTest
    static final ArchRule entity_enum_fields_must_use_string_mapping =
        fields()
            .that().areDeclaredInClassesThat().areAnnotatedWith(Entity.class)
            .and().haveRawType(DescribedPredicate.describe("is Enum", JavaClass::isEnum))
            .should(beAnnotatedWithEnumeratedString())
            .because("ORDINAL 매핑은 Enum 순서 변경 시 데이터 정합성을 파괴하므로 EnumType.STRING을 강제합니다.");

    // 6. cafe 도메인은 cafevisit 도메인에 역방향 의존할 수 없음 (단방향 cafevisit -> cafe 엄수)
    @ArchTest
    static final ArchRule cafe_domain_should_not_depend_on_cafevisit =
        noClasses()
            .that().resideInAPackage("..cafe..")
            .should().dependOnClassesThat().resideInAPackage("..cafevisit..")
            .because("도메인 경계 유지를 위해 cafe 패키지는 cafevisit 패키지에 의존할 수 없습니다.");

    private static ArchCondition<JavaMethod> notReturnEntityTypes() {
        return new ArchCondition<>("not return @Entity directly") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                boolean returnsEntity = method.getReturnType().getAllInvolvedRawTypes().stream()
                    .anyMatch(raw -> raw.isAnnotatedWith(Entity.class));
                if (returnsEntity) {
                    events.add(SimpleConditionEvent.violated(
                        method,
                        String.format("%s.%s()가 @Entity 타입(%s)을 직접 반환/포함하고 있습니다.",
                            method.getOwner().getSimpleName(), method.getName(), method.getReturnType().getName())
                    ));
                }
            }
        };
    }

    private static ArchCondition<JavaMethod> onlyBeParentAssociationSetter() {
        return new ArchCondition<>("only exist for JPA parent association back-reference") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                JavaClass owner = method.getOwner();
                Set<String> parentAssociationFieldNames = owner.getAllFields().stream()
                    .filter(f -> f.isAnnotatedWith(ManyToOne.class) || f.isAnnotatedWith(OneToOne.class))
                    .map(JavaField::getName)
                    .collect(Collectors.toSet());

                String rawSuffix = method.getName().substring(3);
                String camelField = Character.toLowerCase(rawSuffix.charAt(0)) + rawSuffix.substring(1);

                if (!parentAssociationFieldNames.contains(camelField)) {
                    events.add(SimpleConditionEvent.violated(
                        method,
                        String.format("Entity %s.%s()는 부모 연관관계 편의 메서드가 아닌 일반 Setter입니다.",
                            owner.getSimpleName(), method.getName())
                    ));
                }
            }
        };
    }

    private static DescribedPredicate<JavaClass> dependOnSpringDataOrCustomRepository() {
        return new DescribedPredicate<>("depend on a Repository") {
            @Override
            public boolean test(JavaClass javaClass) {
                return javaClass.getFields().stream().anyMatch(field ->
                    field.getRawType().isAssignableTo(Repository.class)
                        || field.getRawType().getPackageName().contains(".repository")
                );
            }
        };
    }

    private static ArchCondition<JavaClass> haveTransactionalAnnotatedMethods() {
        return new ArchCondition<>("have @Transactional on methods") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                boolean hasTxMethod = javaClass.getMethods().stream()
                    .anyMatch(m -> m.isAnnotatedWith(Transactional.class));
                if (!hasTxMethod) {
                    events.add(SimpleConditionEvent.violated(
                        javaClass,
                        String.format("%s는 Repository를 사용하지만 클래스/메서드 어디에도 @Transactional이 없습니다.",
                            javaClass.getSimpleName())
                    ));
                }
            }
        };
    }

    private static ArchCondition<JavaClass> notDeclareTransactionalAnywhere() {
        return new ArchCondition<>("not declare @Transactional on class or any method") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                if (javaClass.isAnnotatedWith(Transactional.class)) {
                    events.add(SimpleConditionEvent.violated(
                        javaClass,
                        String.format("%s 클래스 레벨에 @Transactional이 선언되어 있습니다.", javaClass.getSimpleName())
                    ));
                }
                javaClass.getMethods().stream()
                    .filter(m -> m.isAnnotatedWith(Transactional.class))
                    .forEach(m -> events.add(SimpleConditionEvent.violated(
                        m,
                        String.format("%s.%s() 메서드 레벨에 @Transactional이 선언되어 있습니다.",
                            javaClass.getSimpleName(), m.getName())
                    )));
            }
        };
    }

    private static ArchCondition<JavaField> beAnnotatedWithEnumeratedString() {
        return new ArchCondition<>("be annotated with @Enumerated(EnumType.STRING)") {
            @Override
            public void check(JavaField field, ConditionEvents events) {
                boolean valid = field.tryGetAnnotationOfType(Enumerated.class)
                    .map(ann -> ann.value() == EnumType.STRING)
                    .orElse(false);
                if (!valid) {
                    events.add(SimpleConditionEvent.violated(
                        field,
                        String.format("%s.%s Enum 필드에 @Enumerated(EnumType.STRING)이 누락되었습니다.",
                            field.getOwner().getSimpleName(), field.getName())
                    ));
                }
            }
        };
    }
}
