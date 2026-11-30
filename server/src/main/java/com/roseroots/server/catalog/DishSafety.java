package com.roseroots.server.catalog;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import static com.roseroots.server.catalog.CatalogData.*;

final class DishSafety {
    record Option(String groupId, String groupName, String optionId, String name, Set<Allergen> allergens) {}
    record Evidence(Set<String> ingredients, Set<Allergen> allergens, Set<Option> options, SafetyView review) {}

    private DishSafety() {}

    static Evidence evidence(Dish dish) {
        var options = dish.customizationGroups().stream().flatMap(group -> group.choices().stream().map(choice ->
                new Option(group.id(), group.name(), choice.id(), choice.name(), Set.copyOf(choice.allergens()))))
                .collect(Collectors.toSet());
        return new Evidence(Set.copyOf(dish.ingredients()), Set.copyOf(dish.allergens()), options, dish.safety());
    }

    static boolean recipeChanged(Evidence previous, Evidence current) {
        return previous == null || !previous.ingredients().equals(current.ingredients())
                || !previous.allergens().equals(current.allergens()) || !previous.options().equals(current.options());
    }

    static SafetyView view(DishEntity dish, boolean discloseVerifier) {
        var review = dish.safetyReview;
        if (review == null) {
            return new SafetyView(dish.ingredients == null || dish.ingredients.isEmpty()
                    ? SafetyStatus.INCOMPLETE : SafetyStatus.NEEDS_REVIEW,
                    false, false, false, false, List.of(), null, null, null);
        }
        return new SafetyView(status(dish, review), review.ingredientsReviewed(), review.allergensReviewed(),
                review.crossContactReviewed(), review.optionsReviewed(), review.crossContact(),
                discloseVerifier ? review.verifiedBy() : null, discloseVerifier ? review.verifiedAt() : null,
                review.verifiedVersion());
    }

    static void apply(DishEntity dish, SafetyInput input, boolean recipeChanged, String actor) {
        var prior = dish.safetyReview;
        if (input == null && (prior == null || !recipeChanged)) return;
        if (prior == null && input != null && !input.verify() && !input.ingredientsReviewed()
                && !input.allergensReviewed() && !input.crossContactReviewed() && !input.optionsReviewed()
                && input.crossContact().isEmpty()) return;
        if (prior == null) prior = new SafetyReview(false, false, false, false, List.of(), null, null, null, false);
        var data = input == null ? prior : new SafetyReview(input.ingredientsReviewed(), input.allergensReviewed(),
                input.crossContactReviewed(), input.optionsReviewed(), input.crossContact().stream().distinct().sorted().toList(),
                prior.verifiedBy(), prior.verifiedAt(), prior.verifiedVersion(), prior.stale());
        if (input != null && input.verify()) {
            if (!complete(dish, data)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Record ingredients and confirm review of ingredients, allergens, cross-contact and options before verifying.");
            dish.safetyReview = new SafetyReview(data.ingredientsReviewed(), data.allergensReviewed(),
                    data.crossContactReviewed(), data.optionsReviewed(), data.crossContact(),
                    actor, Instant.now().toString(), dish.editVersion, false);
            return;
        }
        boolean stale = prior.verifiedVersion() != null && (prior.stale() || recipeChanged || !data.equals(prior));
        dish.safetyReview = new SafetyReview(data.ingredientsReviewed(), data.allergensReviewed(), data.crossContactReviewed(),
                data.optionsReviewed(), data.crossContact(), data.verifiedBy(), data.verifiedAt(), data.verifiedVersion(), stale);
    }

    private static SafetyStatus status(DishEntity dish, SafetyReview review) {
        if (review.stale()) return SafetyStatus.REVIEW_REQUIRED;
        if (!complete(dish, review)) return SafetyStatus.INCOMPLETE;
        if (review.verifiedVersion() != null && complete(dish, review)) return SafetyStatus.VERIFIED;
        return SafetyStatus.NEEDS_REVIEW;
    }

    private static boolean complete(DishEntity dish, SafetyReview review) {
        return !dish.ingredients.isEmpty() && review.ingredientsReviewed() && review.allergensReviewed()
                && review.crossContactReviewed() && (dish.customizationGroups.isEmpty() || review.optionsReviewed());
    }
}
