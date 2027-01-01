package dev.huya.connect.sdk;

import java.util.List;

import static dev.huya.connect.sdk.Jce.*;
import static dev.huya.connect.sdk.Protocol.optionalNumber;
import static dev.huya.connect.sdk.Protocol.requireUniqueTags;

/**
 * AI product evidence carried by a gift broadcast. This does not change the historical catalog.
 * Use {@link HuyaValuation#evaluate(HuyaEvent.Business, String)} to check the amount and recipient.
 * @param propsId decimal product ID shared by the gift and both extensions
 * @param priceRaw positive unit price from NonResourceItemEffect.iPropsYb
 * @param propsUseTypeRaw optional use type, independent of the catalog product type
 * @param createLevelRaw optional AI creation level
 */
public record HuyaAiGift(String propsId, long priceRaw, Long propsUseTypeRaw, Long createLevelRaw) {
    private static final int AI_PROPS_INFO = 15;
    private static final int NON_RESOURCE_EFFECT = 16;

    // Distinguish absent AI data from broken evidence, even if a catalog entry exists.
    record Inspection(HuyaAiGift product, boolean invalid) { }
    private static final Inspection ABSENT = new Inspection(null, false);
    private static final Inspection INVALID = new Inspection(null, true);

    // A non-resource effect on its own has no AI semantics. Do not validate unrelated
    // extensions on ordinary catalog gifts, including extensions from future clients.
    private static boolean hasAiMarker(List<Field> extensions) {
        for (Field item : extensions) {
            if (item.type() != 10) continue;
            for (Field field : item.fields()) {
                if (field.tag() == 0 && field.type() <= 3 && field.number() == AI_PROPS_INFO) return true;
            }
        }
        return false;
    }

    static Inspection inspect(Long giftId, List<Field> extensions) {
        if (extensions == null || extensions.isEmpty() || !hasAiMarker(extensions)) return ABSENT;
        Field identity = null, effect = null;
        try {
            for (Field item : extensions) {
                if (item.type() != 10) return INVALID;
                var fields = item.fields();
                requireUniqueTags(fields, 1);
                long type = number(fields, 0, -1);
                if (type == AI_PROPS_INFO) {
                    if (identity != null) return INVALID;
                    identity = item;
                } else if (type == NON_RESOURCE_EFFECT) {
                    if (effect != null) return INVALID;
                    effect = item;
                }
            }
            if (identity == null || effect == null || giftId == null || giftId <= 0) return INVALID;
            var info = decode(bytes(identity.fields(), 1));
            var resource = decode(bytes(effect.fields(), 1));
            requireUniqueTags(info, 2);
            requireUniqueTags(resource, 7);
            String id = giftId.toString();
            if (!id.equals(text(info, 1, null)) || !id.equals(text(resource, 7, null))) return INVALID;
            long price = number(resource, 6, 0);
            if (price <= 0 || price > Integer.MAX_VALUE) return INVALID;
            return new Inspection(new HuyaAiGift(id, price, optionalNumber(resource, 4), optionalNumber(info, 2)), false);
        } catch (IllegalArgumentException malformed) {
            // Keep the original Gift and other items in this frame available for review.
            return INVALID;
        }
    }
}
