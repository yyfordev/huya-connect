package dev.huya.connect.sdk;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static dev.huya.connect.sdk.Jce.*;
import static dev.huya.connect.sdk.Protocol.optionalNumber;

/** All events reference the exact raw application message, including outgoing/unknown commands. */
public interface HuyaEvent {
    /** @return exact application frame shared by all events projected from this message */
    RawFrame raw();
    /** @return original zero-based push vector slot, or -1 for frame-level events */
    default int itemIndex() { return -1; }
    /** @return a resumable item position, or null for frame-level events */
    default HuyaPosition position() {
        return itemIndex() < 0 ? null : new HuyaPosition(raw().sessionId(), raw().sequence(), itemIndex());
    }

    /**
     * One push before business projection. A single frame may contain multiple messages.
     * @param raw enclosing application frame
     * @param uri protocol push type
     * @param group source subscription group
     * @param messageId decimal message ID, possibly null or zero
     * @param name known schema name, otherwise null
     * @param payloadBase64 original item payload
     * @param jce ordered payload fields when applicable
     * @param fields named projection when available
     * @param decodeError payload parsing error, otherwise null
     * @param itemIndex original vector slot, zero for V1
     * @param payloadSha256 digest of this item rather than the enclosing frame
     */
    record Message(RawFrame raw, long uri, String group, String messageId, String name,
                   String payloadBase64, List<Jce.Field> jce, Map<String, Object> fields,
                   String decodeError, int itemIndex, String payloadSha256) implements HuyaEvent {
        /**
         * Copies the field containers for immutable delivery.
         * @param raw enclosing application frame
         * @param uri protocol push type
         * @param group source subscription group
         * @param messageId decimal message ID, possibly null or zero
         * @param name known schema name, otherwise null
         * @param payloadBase64 original item payload
         * @param jce ordered payload fields when applicable
         * @param fields named projection when available
         * @param decodeError payload parsing error, otherwise null
         * @param itemIndex original vector slot, zero for V1
         * @param payloadSha256 digest of this item rather than the enclosing frame
         */
        public Message { jce = List.copyOf(jce); fields = Map.copyOf(fields); }
        /**
         * Constructs a single-item message at index zero and calculates its SHA-256 digest.
         * @param raw enclosing application frame
         * @param uri protocol push type
         * @param group source subscription group
         * @param messageId decimal message ID, possibly null or zero
         * @param name known schema name, otherwise null
         * @param payloadBase64 original item payload
         * @param jce ordered payload fields when applicable
         * @param fields named projection when available
         * @param decodeError payload parsing error, otherwise null
         */
        public Message(RawFrame raw, long uri, String group, String messageId, String name,
                       String payloadBase64, List<Jce.Field> jce, Map<String, Object> fields, String decodeError) {
            this(raw, uri, group, messageId, name, payloadBase64, jce, fields, decodeError, 0,
                    Recording.sha256(Base64.getDecoder().decode(payloadBase64)));
        }
        /** @return true for a nonzero decimal message ID, subject to recipient and URI scoping */
        public boolean hasStableMessageId() { return messageId != null && messageId.matches("[1-9][0-9]{0,19}"); }
    }
    /**
     * Protocol command including unrecognized opcodes.
     * @param raw original frame
     * @param opcode outer command type
     * @param requestId command request ID when present
     * @param jce complete outer fields
     */
    record Command(RawFrame raw, int opcode, String requestId, List<Jce.Field> jce) implements HuyaEvent { }
    /**
     * WUP response evidence. Individual query results apply additional validity checks.
     * @param raw original frame
     * @param requestId WUP request identifier
     * @param function remote function name
     * @param returnCode response-specific code if defined
     * @param header WUP header
     * @param attributes response attributes
     * @param response decoded response fields
     */
    record Snapshot(RawFrame raw, String requestId, String function, Long returnCode,
                    List<Jce.Field> header, List<Jce.Field> attributes, List<Jce.Field> response) implements HuyaEvent { }
    /**
     * A decoding failure retaining its source evidence.
     * @param raw original frame
     * @param reason diagnostic text
     * @param itemIndex affected vector slot, or -1 for a frame-level failure
     * @param uri affected push type when known
     * @param stage decoding step that failed
     */
    record DecodeError(RawFrame raw, String reason, int itemIndex, Long uri, Stage stage) implements HuyaEvent {
        /** Failure in the envelope, individual item, payload decoder or typed projection. */
        public enum Stage {
            /** Frame or outer envelope failure. */ FRAME,
            /** A push vector item could not be read. */ ITEM,
            /** The individual payload was invalid. */ PAYLOAD,
            /** Typed projection failed. */ BUSINESS
        }
        /**
         * Creates a frame-level failure with no item index or URI.
         * @param raw original frame
         * @param reason diagnostic text
         */
        public DecodeError(RawFrame raw, String reason) { this(raw, reason, -1, null, Stage.FRAME); }
    }

    /** Typed view of an existing push. Do not count its generic message as a separate observation. */
    interface Business extends HuyaEvent {
        /** @return generic source message including the original payload and digest */
        Message message();
        default RawFrame raw() { return message().raw(); }
        default int itemIndex() { return message().itemIndex(); }
        /** @return the observed room, which may differ from the protocol room */
        default String roomId() { return raw().roomId(); }
        /** @return the presenter identified by this event type, or null when unavailable */
        default String presenterUid() { return null; }
        /** @return cross-session comparison key, or null when a stable ID or presenter is missing */
        default HuyaMessageKey businessKey() {
            String uid = presenterUid();
            if (uid == null || uid.equals("0") || !message().hasStableMessageId()) return null;
            return new HuyaMessageKey("huya", uid, message().uri(), message().messageId());
        }
    }
    /**
     * Public chat observation.
     * @param message source push
     * @param senderUid decimal sender UID if present
     * @param senderName display name
     * @param content chat text
     */
    record Danmu(Message message, String senderUid, String senderName, String content) implements Business { }
    /**
     * Gift broadcast for URI 6501. Quantities and amounts are nullable protocol values.
     * Use {@link HuyaValuation} to exclude explicit zeros and validate the total.
     * {@link HuyaGiftComboTracker} restores incremental quantities without modifying this event.
     * {@link HuyaGiftPaymentMetrics} groups observations independently of valuation.
     * @param message original push
     * @param presenterUid recipient UID
     * @param senderUid sender UID
     * @param senderName sender display name
     * @param giftId product ID
     * @param giftName displayed product name
     * @param count quantity on this push
     * @param countByGroup per-group quantity field
     * @param group group number
     * @param comboSequenceId combo identifier, not an order key
     * @param payId payment reference, possibly empty
     * @param payTypeRaw optional payment source code for diagnostics only
     * @param payTotalRaw reported amount for this push, not net income
     * @param protocolRoomId room ID carried in the payload, possibly zero
     * @param homeOwnerUid room owner
     * @param presenterName recipient display name
     * @param presenterAvatar recipient avatar field
     * @param senderAvatar sender avatar field
     * @param sendContent attached text
     * @param comboStatusRaw combo state code
     * @param comboScoreRaw combo score field
     * @param multiSendRaw multiple-send flag
     * @param eventTypeRaw event type field
     * @param businessRaw business flag
     * @param extraUids additional user identifiers
     * @param businessData extension fields
     * @param catalog point-in-time directory match
     */
    record Gift(Message message, String presenterUid, String senderUid, String senderName,
                Long giftId, String giftName, Long count, Long countByGroup, Long group,
                String comboSequenceId, String payId, Long payTypeRaw, Long payTotalRaw,
                String protocolRoomId, String homeOwnerUid, String presenterName, String presenterAvatar,
                String senderAvatar, String sendContent, Long comboStatusRaw, Long comboScoreRaw,
                Long multiSendRaw, Long eventTypeRaw, Long businessRaw, List<String> extraUids,
                List<Jce.Field> businessData, HuyaCatalogMatch catalog) implements Business {
        /**
         * Copies optional lists and normalizes an absent directory to CATALOG_UNAVAILABLE.
         * @param message original push
         * @param presenterUid recipient UID
         * @param senderUid sender UID
         * @param senderName sender display name
         * @param giftId product ID
         * @param giftName displayed product name
         * @param count quantity on this push
         * @param countByGroup per-group quantity field
         * @param group group number
         * @param comboSequenceId combo identifier, not an order key
         * @param payId payment reference, possibly empty
         * @param payTypeRaw payment type code
         * @param payTotalRaw reported amount for this push, not net income
         * @param protocolRoomId room ID carried in the payload, possibly zero
         * @param homeOwnerUid room owner
         * @param presenterName recipient display name
         * @param presenterAvatar recipient avatar field
         * @param senderAvatar sender avatar field
         * @param sendContent attached text
         * @param comboStatusRaw combo state code
         * @param comboScoreRaw combo score field
         * @param multiSendRaw multiple-send flag
         * @param eventTypeRaw event type field
         * @param businessRaw business flag
         * @param extraUids additional user identifiers
         * @param businessData extension fields
         * @param catalog point-in-time directory match
         */
        public Gift {
            if (extraUids != null) extraUids = List.copyOf(extraUids);
            if (businessData != null) businessData = List.copyOf(businessData);
            if (catalog == null) catalog = HuyaCatalogMatch.UNAVAILABLE;
        }
        /**
         * Constructs a gift without extended fields or historical catalog context.
         * @param message original push
         * @param presenterUid recipient UID
         * @param senderUid sender UID
         * @param senderName sender display name
         * @param giftId product ID
         * @param giftName displayed product name
         * @param count quantity on this push
         * @param countByGroup per-group quantity field
         * @param group group number
         * @param comboSequenceId combo identifier, not an order key
         * @param payId payment reference, possibly empty
         * @param payTypeRaw payment type code
         * @param payTotalRaw reported amount for this push, not net income
         */
        public Gift(Message message, String presenterUid, String senderUid, String senderName,
                    Long giftId, String giftName, Long count, Long countByGroup, Long group,
                    String comboSequenceId, String payId, Long payTypeRaw, Long payTotalRaw) {
            this(message, presenterUid, senderUid, senderName, giftId, giftName, count, countByGroup, group,
                    comboSequenceId, payId, payTypeRaw, payTotalRaw, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, HuyaCatalogMatch.UNAVAILABLE);
        }
        /** @return true if a nonblank payment reference was observed */
        public boolean hasPayId() { return payId != null && !payId.isBlank(); }
        /** @return true if the broadcast contains a nonzero combo identifier */
        public boolean hasCombo() {
            return comboSequenceId != null && !comboSequenceId.isBlank() && !"0".equals(comboSequenceId);
        }
        /**
         * @return validated AI identity and unit price, or null for absent or inconsistent extensions.
         * Quantity, total and business eligibility are checked separately by {@link HuyaValuation}.
         */
        @com.fasterxml.jackson.annotation.JsonProperty("aiGift")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        public HuyaAiGift aiGift() { return HuyaAiGift.inspect(giftId, businessData).product(); }
        /**
         * Compares directory unit price times quantity to the reported amount without overflow.
         * @return whether the values match, or null when any input is missing
         */
        public Boolean matchesCatalogPrice() {
            if (payTotalRaw == null || count == null || catalog.priceRaw() == null) return null;
            return matchesUnitPrice(catalog.priceRaw());
        }
        boolean matchesUnitPrice(long priceRaw) {
            return count != null && payTotalRaw != null && BigInteger.valueOf(priceRaw)
                    .multiply(BigInteger.valueOf(count)).equals(BigInteger.valueOf(payTotalRaw));
        }
    }
    /**
     * Viewer entry. Read named entry details from the source message.
     * @param message original push
     */
    record Entry(Message message) implements Business { }

    /**
     * URI 1020001 guardian notice. A change in level does not determine the term.
     * @param message source push
     * @param presenterUid recipient UID
     * @param presenterName recipient display name
     * @param levelRaw current guardian level
     * @param guardianUid guardian UID
     * @param guardianName guardian display name
     * @param noticeTypeRaw business or entry notice type
     * @param openDays added days on this notice
     * @param previousLevelRaw preceding level
     * @param nobleLevelRaw associated noble level
     * @param guardianAvatar guardian avatar
     * @param gameId game or category identifier
     * @param guardTypeRaw guardian product type
     * @param presenterAvatar presenter avatar
     * @param commemorateDayRaw raw anniversary field
     * @param endTimeRaw raw expiry field
     * @param accompanyDays observed companionship days
     * @param guardName product display name
     * @param operationTypeRaw raw operation code
     */
    record Guardian(Message message, String presenterUid, String presenterName, Long levelRaw,
                    String guardianUid, String guardianName, Long noticeTypeRaw, Long openDays,
                    Long previousLevelRaw, Long nobleLevelRaw, String guardianAvatar, Long gameId,
                    Long guardTypeRaw, String presenterAvatar, Long commemorateDayRaw, Long endTimeRaw,
                    Long accompanyDays, String guardName, Long operationTypeRaw) implements Business {
        /**
         * Extracts named guardian fields from the ordered source payload.
         * @param message original guardian notification
         */
        public Guardian(Message message) {
            this(message, id(message.jce(), 0), text(message.jce(), 1, null), optionalNumber(message.jce(), 2),
                    id(message.jce(), 3), text(message.jce(), 4, null), optionalNumber(message.jce(), 5),
                    optionalNumber(message.jce(), 6), optionalNumber(message.jce(), 7), optionalNumber(message.jce(), 8),
                    text(message.jce(), 9, null), optionalNumber(message.jce(), 10), optionalNumber(message.jce(), 11),
                    text(message.jce(), 12, null), optionalNumber(message.jce(), 13), optionalNumber(message.jce(), 14),
                    optionalNumber(message.jce(), 15), text(message.jce(), 16, null), optionalNumber(message.jce(), 17));
        }
        /** Interpretation of notice and operation codes. ENTRY does not represent a purchase. */
        public enum Operation {
            /** Open notification. */ OPEN,
            /** Renewal notification. */ RENEW,
            /** An arrival with no standard value. */ ENTRY,
            /** Unrecognized operation. */ UNKNOWN
        }
        /** @return recognized operation or UNKNOWN for ambiguous evidence */
        @com.fasterxml.jackson.annotation.JsonProperty("operation")
        public Operation operation() {
            if (Long.valueOf(1).equals(noticeTypeRaw)) return Operation.ENTRY;
            if (!Long.valueOf(0).equals(noticeTypeRaw)) return Operation.UNKNOWN;
            if (Long.valueOf(1).equals(operationTypeRaw)) return Operation.OPEN;
            if (Long.valueOf(2).equals(operationTypeRaw)) return Operation.RENEW;
            return Operation.UNKNOWN;
        }
        /** @return product standard times added days divided by 30, or null for entry, unknown or invalid terms */
        @com.fasterxml.jackson.annotation.JsonProperty("standardValueYuan")
        public BigDecimal standardValueYuan() { return HuyaValuation.guardianValue(this); }
    }
    /**
     * A primary notice or supplementary evidence. {@link HuyaValuation} can assign a standard
     * value to a primary notice without inferring the paid term, actual price or settlement.
     * @param message source push
     * @param presenterUid associated presenter
     * @param userUid user identifier when explicitly available
     * @param product ordinary, Plus or unknown
     * @param hint display wording only
     * @param operationTypeRaw original state change code if present
     * @param varietyRaw variety code
     * @param flagRaw identity status flag
     * @param expiresAtRaw original expiry field
     * @param displayName optional display text, not an identity
     * @param displayIcon optional display icon
     */
    record SuperFan(Message message, String presenterUid, String userUid, Product product, Hint hint,
                    Long operationTypeRaw, Long varietyRaw, Long flagRaw, Long expiresAtRaw,
                    String displayName, String displayIcon) implements Business {
        /** Product supported by the visible label or structured state. */
        public enum Product {
            /** Ordinary membership. */ ORDINARY,
            /** Plus membership. */ PLUS,
            /** Absent or conflicting evidence. */ UNKNOWN
        }
        /** OPEN_TEXT may also accompany a renewal. Never infer an order from display text. */
        public enum Hint {
            /** Opening wording can accompany renewal. */ OPEN_TEXT,
            /** Explicit renewal wording. */ RENEWAL,
            /** No reliable operation text. */ UNKNOWN
        }
        /** @return true for the main rich-text notice, false for supplementary evidence */
        @com.fasterxml.jackson.annotation.JsonProperty("primaryNotice")
        public boolean primaryNotice() { return message.uri() == 2001231; }
    }
    /**
     * Broadcast start or stop notification. Consult the live query for replay state.
     * @param message original push
     * @param live true for a start push and false for a stop push
     * @param presenterUid presenter UID if supplied
     */
    record Live(Message message, boolean live, String presenterUid) implements Business { }
}
