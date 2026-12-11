package com.orders.messages.orders_demo.app.order;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.orders.messages.orders_demo.app.order.api.OrderData;
import com.orders.messages.orders_demo.app.order.api.OrderInternalApi;
import com.orders.messages.orders_demo.app.order.api.OrderItemResponse;
import com.orders.messages.orders_demo.app.order.api.OrderResponse;
import com.orders.messages.orders_demo.app.order.internal.OrderEntity;
import com.orders.messages.orders_demo.app.order.internal.OrderMapper;
import com.orders.messages.orders_demo.app.order.internal.OrderRepository;
import com.orders.messages.orders_demo.app.order.internal.OrderStatus;
import com.orders.messages.orders_demo.app.order.internal.exceptions.InvalidOrderStateException;
import com.orders.messages.orders_demo.app.order.internal.exceptions.OrderNotFoundException;
import com.orders.messages.orders_demo.app.order.internal.order_item.OrderItemMapper;

@Service
public class OrderInternalApiImpl implements OrderInternalApi {
    private final OrderRepository orderRepository;

    public OrderInternalApiImpl(OrderRepository orderRepository) {
        this.orderRepository = orderRepository;
    }

    @Override
    public OrderResponse getOrderById(UUID id) {
        OrderEntity order = getOrder(id);

        return OrderMapper.toResponse(order);
    }

    @Override
    @Transactional
    public void markAsPaid(UUID id) {
        OrderEntity order = getOrder(id);

        order.markAsPaid();

        orderRepository.save(order);
    }

    @Override
    @Transactional
    public void markAsPaymentInProgress(UUID orderId) {
        OrderEntity order = getOrder(orderId);

        if (order.getItems().isEmpty() || order.getAmountTotal().signum() <= 0) {
            throw new InvalidOrderStateException(
                    "Order must contain items and have a positive total to start payment.");
        }

        order.paymentInProgress();

        orderRepository.save(order);
    }

    @Override
    @Transactional
    public void markAsPending(UUID orderId) {
        OrderEntity order = getOrder(orderId);

        order.markAsPending();

        orderRepository.save(order);
    }

    @Override
    public void validateCanReceivePayment(UUID id) {
        OrderEntity order = getOrder(id);

        if (!OrderStatus.PAYMENT_IN_PROGRESS.equals(order.getStatus())) {
            throw new InvalidOrderStateException("Only pending orders can be modified.");
        }
    }

    @Override
    public OrderData getOrderDataForPayment(UUID orderId) {
        OrderEntity order = getOrder(orderId);

        order.validateCanAcceptPayments();

        return new OrderData(
                order.getId(),
                order.getCustomerId(),
                order.getCurrency(),
                order.getAmountTotal());
    }

    @Override
    public void validateOrderExists(UUID orderId) {
        if (!orderRepository.existsById(orderId)) {
            throw new OrderNotFoundException(orderId);
        }
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrderItemResponse> getAllOrderItemsFromOrder(UUID orderId) {
        return getOrder(orderId).getItems().stream()
                .map(OrderItemMapper::toResponse)
                .toList();
    }

    @Override
    @Transactional
    public void markAsRefunded(UUID orderId) {
        OrderEntity order = getOrder(orderId);

        order.refund();

        orderRepository.save(order);
    }

    @Override
    @Transactional
    public void restorePaidAfterRefundFailure(UUID orderId) {

        OrderEntity order = getOrder(orderId);

        order.restorePaidAfterRefundFailure();

        orderRepository.save(order);
    }

    private OrderEntity getOrder(UUID id) {
        return orderRepository.findById(id).orElseThrow(() -> new OrderNotFoundException(id));
    }
}
