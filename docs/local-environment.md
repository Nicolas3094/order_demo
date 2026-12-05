# Entorno local de Orders Demo

Esta guía levanta la API desde VS Code con PostgreSQL, Mailpit y Stripe en su entorno de prueba. No requiere un frontend. Ejecuta los comandos desde la raíz del repositorio, salvo que se indique otra cosa.

## Requisitos

- Java 21 y el soporte de Java para VS Code.
- Docker Desktop iniciado.
- Stripe CLI instalada y acceso al entorno de prueba de tu cuenta.
- Bruno para enviar peticiones a la API.

El repositorio incluye Maven Wrapper; no necesitas instalar Maven por separado. La clase principal es `com.orders.messages.orders_demo.OrdersDemoApplication`.

## 1. Iniciar PostgreSQL

Si ya tienes un contenedor configurado, inícialo desde Docker Desktop. Comprueba su base de datos, usuario y puerto publicado y usa esos valores en el paso 4. No crees un segundo contenedor para la misma instancia.

Para un entorno nuevo, este ejemplo usa PostgreSQL 16 y publica el puerto local `5433`:

```bash
docker run --name orders-demo-postgres \
  -e POSTGRES_DB=orders_demo \
  -e POSTGRES_USER=orders_user \
  -e POSTGRES_PASSWORD=local_password \
  -p 127.0.0.1:5433:5432 \
  -v orders-demo-postgres-data:/var/lib/postgresql/data \
  -d postgres:16
```

`local_password` es una contraseña de ejemplo para desarrollo local. El volumen conserva la base de datos al eliminar y recrear el contenedor, siempre que reutilices ese mismo volumen. Cambiar las variables `POSTGRES_*` no modifica automáticamente una base ya inicializada en el volumen.

En los siguientes arranques del contenedor de ejemplo basta con:

```bash
docker start orders-demo-postgres
```

La aplicación usa `spring.jpa.hibernate.ddl-auto=update`: Hibernate actualiza el esquema al arrancar. Esta es la configuración actual de desarrollo; no sustituye un sistema de migraciones para producción.

## 2. Iniciar Mailpit

```bash
docker compose -f compose.mailpit.yaml up -d
```

- Bandeja de correo: <http://localhost:8025>.
- Servidor SMTP usado por Spring: `localhost:1025`.

Los puertos `8025` y `1025` tienen funciones distintas. No necesitas una cuenta de correo real ni credenciales SMTP para esta configuración. El Compose actual no configura almacenamiento persistente de correos; no dependas de ellos entre reinicios.

## 3. Conectar Stripe CLI

En una terminal, inicia sesión:

```bash
stripe login
```

Autoriza la CLI para la misma cuenta y entorno de prueba cuya clave secreta usará la aplicación. Después ejecuta:

```bash
stripe listen \
  --events payment_intent.succeeded,checkout.session.expired,checkout.session.async_payment_failed \
  --forward-to http://localhost:8080/api/v1/webhooks/stripe
```

Espera el mensaje `Ready!`. Copia el secreto `whsec_...` que muestra y deja esa terminal abierta. La CLI reenvía los eventos a tu API y muestra su respuesta HTTP. No necesitas registrar una URL pública para recibirlos localmente.

La CLI no es el servidor de pagos: si la detienes, Stripe sigue procesando pagos y la reconciliación puede consultar su API, pero tu aplicación deja de recibir estos webhooks locales.

Referencias: [listener local](https://docs.stripe.com/cli/listen) y [tarjetas de prueba](https://docs.stripe.com/testing).

## 4. Configurar VS Code

Crea o edita `.vscode/launch.json`. `env` debe estar dentro de la configuración Java, al mismo nivel que `mainClass`:

```json
{
  "version": "0.2.0",
  "configurations": [
    {
      "type": "java",
      "name": "Orders Demo",
      "request": "launch",
      "mainClass": "com.orders.messages.orders_demo.OrdersDemoApplication",
      "env": {
        "DB_URL": "jdbc:postgresql://localhost:5433/orders_demo",
        "DB_USER": "orders_user",
        "DB_PW": "local_password",
        "STRIPE_API_KEY": "sk_test_REEMPLAZAR",
        "STRIPE_WEBHOOK_SECRET": "whsec_REEMPLAZAR"
      }
    }
  ]
}
```

Adapta las credenciales de PostgreSQL a tu contenedor. Sustituye los valores de Stripe por la clave secreta del entorno de prueba y el secreto del listener local. `pk_test_...` es una clave publicable y no sirve como clave secreta del backend.

`application.properties` ya referencia estas variables. Las URLs de retorno actuales son:

```properties
payments.stripe.success-url=http://localhost:3000/checkout/success
payments.stripe.cancel-url=http://localhost:3000/checkout/cancel
```

Estas URLs apuntan al futuro frontend; no son el webhook. Sin frontend en el puerto `3000`, la redirección puede fallar aunque el pago ya se haya confirmado mediante webhook. Volver a `cancel-url` no cancela el pago por sí solo.

`.vscode/` está ignorado por Git. Mantén las claves reales fuera de los archivos versionados. Las variables de `launch.json` solo se aplican cuando arrancas mediante esa configuración; no se transfieren a una terminal ni a `./mvnw spring-boot:run`.

## 5. Iniciar la API

En VS Code selecciona **Run and Debug → Orders Demo** y pulsa **F5**.

Comprueba que aparezca el mensaje `Started OrdersDemoApplication` y que la aplicación escuche en `8080`. No basta con ver `BUILD SUCCESS`: Spring puede haber fallado durante el arranque.

La dirección base para Bruno es `http://localhost:8080/api/v1`. PostgreSQL debe estar disponible antes de arrancar Spring; Mailpit debe estar disponible antes de solicitar correos.

## 6. Preparar cuentas y productos

1. Registra una cuenta mediante `POST /api/v1/auth/register`. El registro crea tanto el cliente como la cuenta; ya no existe `POST /api/v1/customers`.
2. Abre Mailpit y copia el token del enlace de verificación.
3. Envía `POST /api/v1/auth/verify-email` con `{"token":"TOKEN_DEL_CORREO"}`. Abrir el enlace en el navegador no verifica el correo sin un frontend que complete esa operación.
4. Inicia sesión mediante `POST /api/v1/auth/login`. Usa `accessToken` como Bearer en Bruno.

Para crear productos necesitas una cuenta `ADMIN`. Actualmente no hay un endpoint para asignar roles. Solo para preparar el entorno local, puedes promover una cuenta previamente registrada:

```bash
docker exec -it orders-demo-postgres psql -U orders_user -d orders_demo
```

Dentro de PostgreSQL:

```sql
UPDATE user_account
SET role = 'ADMIN'
WHERE email = 'admin@example.com';
```

Usa el email de la cuenta que registraste y adapta el nombre del contenedor si utilizas otro. `\q` sale de `psql`. Vuelve a iniciar sesión con esa cuenta para crear productos; utiliza una cuenta `CUSTOMER` verificada para probar compras.

Los detalles de registro, login, verificación y recuperación están en [Auth](auth.md).

## 7. Comprobar un checkout

Con un producto disponible:

1. Crea una orden para el `customerId` del cliente autenticado.
2. Agrega artículos por su SKU.
3. Envía `POST /api/v1/orders/{orderId}/payments` con un cuerpo como este:

```json
{
  "provider": "STRIPE",
  "idempotencyKey": "prueba-local-001"
}
```

Guarda `paymentAttemptId`, `providerCheckoutId` y `checkoutUrl`. Reutiliza la misma clave si reintentas esa misma operación por un timeout o pérdida de respuesta. Un intento nuevo, después de cancelar o cerrar el anterior, utiliza una clave nueva.

Abre `checkoutUrl`. Para pagar correctamente en pruebas usa `4242 4242 4242 4242`, fecha futura y CVC de tres dígitos. Para simular un rechazo genérico usa `4000 0000 0000 0002`; puedes introducir después la tarjeta válida en el mismo checkout.

Con un pago exitoso, el listener debe mostrar `payment_intent.succeeded` y respuesta `200`. Consulta en Bruno:

- `GET /api/v1/orders/{orderId}`: estado `PAID`.
- `GET /api/v1/orders/{orderId}/payments/{paymentId}`: estado `SUCCEEDED`.
- `GET /api/v1/orders/{orderId}/payments`: no debe haber intentos adicionales por recibir o repetir el webhook.

El stock se reserva al iniciar el checkout. El webhook de éxito no debe volver a descontarlo.

Para expirar una sesión abierta sin pagar y probar el webhook de cancelación:

```bash
stripe checkout sessions expire cs_test_REEMPLAZAR
```

Usa el `providerCheckoutId` de ese checkout, no el UUID local. Espera `checkout.session.expired` con `200`, pago `CANCELLED`, orden `PENDING_PAYMENT` y stock restaurado.

## 8. Reconciliación y tests

Para comprobar la recuperación sin webhook, crea un checkout, detén `stripe listen` y completa el pago en Stripe. Mantén Spring, PostgreSQL e internet funcionando. El job revisa por defecto los intentos que llevan al menos 15 minutos sin actualizarse y vuelve a ejecutarse 60 segundos después de terminar cada recorrido. Debe recuperar `SUCCEEDED` y `PAID` sin otro descuento de stock.

Los 15 minutos son el umbral para consultar el estado, no la expiración de la sesión de Stripe. Una sesión abierta y sin pagar puede continuar en proceso después de esa revisión.

La suite automatizada se ejecuta con:

```bash
./mvnw clean test
```

Los tests con Testcontainers crean sus propios contenedores; necesitan Docker Desktop, pero no usan el contenedor manual como base de datos de pruebas. Los tests del proveedor usan un servidor HTTP local compartido, sin cobrar ni llamar a Stripe real. `AuthLifecycleIntegrationTest` levanta también su propio Mailpit.

## Problemas frecuentes

| Síntoma | Qué revisar |
|---|---|
| Hibernate no puede obtener el dialecto o conectar | Contenedor PostgreSQL iniciado, puerto publicado, `DB_URL`, `DB_USER` y `DB_PW` |
| Stripe indica API key inválida | Clave completa `sk_test_...` y arranque mediante la configuración Java que contiene `env` |
| Webhook con firma inválida | `STRIPE_WEBHOOK_SECRET` debe coincidir con el `whsec_...` del listener; reinicia Spring tras cambiarlo |
| La CLI no llega al webhook | Spring en `8080`, listener abierto, ruta `/api/v1/webhooks/stripe` y mismo entorno de Stripe |
| Bruno responde `401` | Bearer correcto y vigente; vuelve a iniciar sesión y comprueba que sigues conectado a la misma base de datos |
| No llega el correo | Mailpit iniciado, SMTP en `1025`; la bandeja web está en `8025` |
| Enlace del correo o retorno de Checkout no carga | Es una URL del frontend en `3000`; sin frontend utiliza los endpoints de la API para verificar el resultado |
| El job no avanza mientras el equipo está suspendido | La aplicación local no ejecuta tareas durante suspensión; vuelve a revisar cuando el equipo esté activo |

## Apagar y volver a iniciar

Detén Spring desde VS Code y el listener con **Ctrl+C**. Para los contenedores de esta guía:

```bash
docker stop orders-demo-postgres
docker compose -f compose.mailpit.yaml down
```

Para volver, inicia Docker Desktop y repite los pasos de PostgreSQL, Mailpit, listener y API. Conserva el volumen de PostgreSQL si quieres mantener cuentas, productos y órdenes. Los pagos en el entorno de Stripe no se borran al apagar los contenedores locales.
