import assert from 'node:assert/strict';
import { test } from 'node:test';
import { total } from './cart.js';

test('수량을 반영해 합계를 낸다', () => {
  assert.equal(total([{ price: 1000, qty: 3 }, { price: 500, qty: 2 }]), 4000);
});

test('할인율을 적용한다', () => {
  assert.equal(total([{ price: 1000, qty: 2 }], 0.1), 1800);
});
