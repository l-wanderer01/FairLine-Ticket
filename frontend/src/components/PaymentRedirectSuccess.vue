<script setup lang="ts">
import { onMounted, ref } from "vue";
import { getToken } from "../services/auth";
import { buildApiUrl } from "../services/api";
import { cancelPayment } from "../data/payments";
import { clearActivePaymentSession } from "../services/paymentSession";

const emit = defineEmits<{
  navigate: [path: string];
}>();

const loading = ref(true);
const errorMessage = ref<string | null>(null);
const waiting = ref<WaitingPayment | null>(null);
const cancelMessage = ref("");
const canceling = ref(false);

interface WaitingPayment {
  paymentId: string;
  deposit?: { bankCode: string; accountNumber: string; amount: number; dueAt: string };
}

// 가상계좌를 발급하는 은행: https://docs.tosspayments.com/codes/org-codes
const BANK_NAMES: Record<string, string> = {
  "03": "IBK기업은행",
  "06": "KB국민은행",
  "07": "Sh수협은행",
  "11": "NH농협은행",
  "20": "우리은행",
  "31": "iM뱅크(대구)",
  "32": "부산은행",
  "34": "광주은행",
  "37": "전북은행",
  "39": "경남은행",
  "71": "우체국예금보험",
  "81": "하나은행",
  "88": "신한은행"
};

async function cancelDeposit() {
  const token = getToken();
  if (!waiting.value || !token) {
    return;
  }
  canceling.value = true;
  try {
    await cancelPayment(waiting.value.paymentId, token, {
      reasonCode: "USER_CANCEL_BUTTON",
      source: "DEPOSIT_WAITING",
      clientRoute: "/payments/success"
    });
    emit("navigate", "/concert/seat");
  } catch (error) {
    console.error("Deposit cancel error:", error);
    cancelMessage.value = "결제를 취소하지 못했습니다. 이미 입금했다면 마이페이지에서 확인해주세요.";
  } finally {
    canceling.value = false;
  }
}

async function confirmPayment(paymentKey: string, orderId: string, amount: number) {
  const token = getToken();
  if (!token) {
    throw new Error("로그인이 만료되었습니다. 다시 로그인 후 결제를 확인해주세요.");
  }
  const response = await fetch(buildApiUrl("/api/payments/confirm"), {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`
    },
    body: JSON.stringify({
      paymentKey,
      orderId,
      amount,
    }),
  });

  if (!response.ok) {
    const body = await response.json().catch(() => null);
    throw new Error(body?.message ?? `Confirm failed (${response.status})`);
  }

  return await response.json();
}

onMounted(async () => {
  const params = new URLSearchParams(window.location.search);
  const paymentKey = params.get("paymentKey") ?? "";
  const orderId = params.get("orderId") ?? "";
  const amount = Number(params.get("amount") ?? 0);

  if (!paymentKey || !orderId || !amount) {
    errorMessage.value = "결제 승인에 필요한 정보가 누락되었습니다.";
    loading.value = false;
    return;
  }

  try {
    const result = await confirmPayment(paymentKey, orderId, amount);

    clearActivePaymentSession();
    if (result.status !== "CONFIRMED") {
      // 가상계좌: 입금이 확인되어야 예매가 확정된다.
      waiting.value = result;
      loading.value = false;
      return;
    }
    // confirm 성공 → 완료 페이지 이동
    emit("navigate", `/concert/confirm?bookingId=${result.bookingId}`);
  } catch (error: any) {
    console.error("Confirm error:", error);

    emit(
      "navigate",
      `/payments/fail?code=CONFIRM_FAILED&message=${encodeURIComponent(
        error?.message ?? "결제 승인 처리 중 오류가 발생했습니다."
      )}&orderId=${encodeURIComponent(orderId)}`
    );
  }
});
</script>

<template>
  <div class="mx-auto mt-24 max-w-[560px] text-center">
    <div v-if="loading">
      <h2 class="text-xl font-bold text-[#333]">결제 확인 중...</h2>
      <p class="mt-2 text-sm text-[#666]">
        잠시만 기다려주세요.
      </p>
    </div>

    <div v-if="waiting">
      <h2 class="text-xl font-bold text-[#333]">입금 대기</h2>
      <p class="mt-2 text-sm text-[#666]">입금이 확인되면 예매가 확정됩니다. 마이페이지에서 확인해주세요.</p>
      <dl v-if="waiting.deposit" class="mx-auto mt-6 grid max-w-[360px] grid-cols-[auto_1fr] gap-x-6 gap-y-2 text-left text-sm text-[#333]">
        <dt class="text-[#666]">은행</dt>
        <dd>{{ BANK_NAMES[waiting.deposit.bankCode] ?? `은행 코드 ${waiting.deposit.bankCode}` }}</dd>
        <dt class="text-[#666]">계좌번호</dt>
        <dd class="font-bold">{{ waiting.deposit.accountNumber }}</dd>
        <dt class="text-[#666]">입금액</dt>
        <dd>{{ waiting.deposit.amount.toLocaleString() }}원</dd>
        <dt class="text-[#666]">입금 기한</dt>
        <dd class="font-bold text-red-600">{{ new Date(waiting.deposit.dueAt).toLocaleString('ko-KR') }}</dd>
      </dl>
      <p class="mt-4 text-sm text-[#666]">기한까지 입금하지 않으면 예약이 취소되고 좌석이 해제됩니다. 화면을 닫기 전에 계좌번호를 저장해주세요.</p>
      <p v-if="cancelMessage" class="mt-2 text-sm text-red-600">{{ cancelMessage }}</p>
      <button class="mt-6 rounded border border-[#ddd] px-4 py-2 text-sm text-[#666]" :disabled="canceling" @click="cancelDeposit">결제 취소</button>
    </div>

    <div v-if="errorMessage">
      <h2 class="text-xl font-bold text-red-600">오류 발생</h2>
      <p class="mt-2 text-sm text-[#666]">
        {{ errorMessage }}
      </p>
    </div>
  </div>
</template>
