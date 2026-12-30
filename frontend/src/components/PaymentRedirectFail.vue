<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { failPayment } from "../data/payments";
import { ApiError } from "../services/api";
import { getToken } from "../services/auth";
import { clearActivePaymentSession, getActivePaymentSession } from "../services/paymentSession";

const emit = defineEmits<{
  navigate: [path: string];
}>();

const params = new URLSearchParams(window.location.search);
const code = computed(() => String(params.get("code") ?? "PAYMENT_FAILED"));
const message = computed(() => String(params.get("message") ?? "결제가 실패했습니다."));
const orderId = computed(() => String(params.get("orderId") ?? ""));

const result = ref<"loading" | "failed" | "unresolved">("loading");
const serverMessage = ref("");

onMounted(async () => {
  // 구매자가 결제창에서 취소하면 토스가 orderId를 전달하지 않으므로, 저장해 둔 paymentId로 알린다.
  const session = getActivePaymentSession();
  const token = getToken();
  if (!session) {
    result.value = "failed";
    return;
  }
  if (!token) {
    result.value = "unresolved";
    return;
  }
  try {
    await failPayment(session.paymentId, token, code.value, message.value);
    result.value = "failed";
  } catch (error) {
    // 409: 토스에서 이미 승인됐거나 승인 결과를 확인 중이다. 그 밖의 실패는 만료 스케줄러가 정리한다.
    result.value = "unresolved";
    serverMessage.value = error instanceof ApiError && error.status === 409 ? error.message : "";
  }
  clearActivePaymentSession();
});
</script>

<template>
  <div style="max-width: 560px; margin: 80px auto; text-align: center;">
    <h2 v-if="result === 'loading'">결제 결과 확인 중...</h2>
    <template v-else-if="result === 'failed'">
      <h2>결제 실패</h2>
      <p style="margin-top: 12px;">{{ message }}</p>
      <p style="margin-top: 8px;">예약이 취소되었습니다. 좌석을 다시 선택해주세요.</p>
    </template>
    <template v-else>
      <h2>결제 결과 확인 필요</h2>
      <p style="margin-top: 12px;">{{ serverMessage || '결제 결과를 확인하지 못했습니다. 잠시 후 마이페이지에서 확인해주세요.' }}</p>
    </template>

    <div v-if="result !== 'loading'" style="margin-top: 12px; font-size: 14px; opacity: 0.8;">
      <div>code: {{ code }}</div>
      <div v-if="orderId">orderId: {{ orderId }}</div>
    </div>

    <div v-if="result !== 'loading'" style="margin-top: 20px; display: flex; gap: 8px; justify-content: center;">
      <button v-if="result === 'failed'" @click="emit('navigate', '/concert/seat')">좌석 선택으로</button>
      <button v-else @click="emit('navigate', '/mypage')">마이페이지로</button>
    </div>
  </div>
</template>
