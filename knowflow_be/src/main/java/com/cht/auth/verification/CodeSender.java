package com.cht.auth.verification;

/**
 * 楠岃瘉鐮佸彂閫佸櫒鎺ュ彛銆�
 * <p>
 * 鎶借薄鐪熷疄鍙戦€佽�屼负锛堢煭淇�/閭�浠�/绔欏唴锛夛紝鏀�鎸佷笉鍚屽満鏅�涓庤处鍙锋爣璇嗐€�
 * 榛樿�ゅ疄鐜板彲涓烘棩蹇楄緭鍑猴紝鐢熶骇鐜�澧冨彲鏇挎崲涓虹��涓夋柟鏈嶅姟闆嗘垚銆�
 */
public interface CodeSender {

    /**
     * 鍙戦€侀獙璇佺爜鍒版寚瀹氭爣璇嗐€�
     *
     * @param scene         楠岃瘉鐮佸満鏅�锛圧EGISTER/LOGIN/RESET_PASSWORD锛夈€�
     * @param identifier    鏍囪瘑锛堟墜鏈哄彿鎴栭偖绠憋級銆�
     * @param code          楠岃瘉鐮佸唴瀹广€�
     * @param expireMinutes 楠岃瘉鐮佹湁鏁堟湡锛堝垎閽燂級銆�
     */
    void sendCode(VerificationScene scene, String identifier, String code, int expireMinutes);
}
