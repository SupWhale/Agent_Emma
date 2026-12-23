/** 장바구니 합계. discountRate는 0~1 (0.1이면 10% 할인). */
export function total(items, discountRate = 0) {
  const sum = items.reduce((acc, item) => acc + item.price, 0);
  return Math.round(sum * (1 - discountRate));
}
