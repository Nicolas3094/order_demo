# Autenticación y permisos

La API usa tokens Bearer opacos almacenados como hashes en PostgreSQL. Esta guía describe el comportamiento implementado, los ejemplos para Bruno y los permisos de las cuentas `CUSTOMER` y `ADMIN`.

En los ejemplos, la aplicación corre en `http://localhost:8080`. Los cuerpos JSON se envían con `Content-Type: application/json`.

## Cuenta, cliente y sesión

`UserAccount` guarda las credenciales, el rol y la verificación del email. `Customer` representa al cliente que realiza pedidos. El registro crea ambos en una transacción: si falla cualquiera de las operaciones, no se confirma el registro.

Cada login genera un token de acceso independiente, válido por 30 minutos. Una cuenta puede tener varias sesiones abiertas. El token no es un JWT y no hay endpoint de refresh: después de caducar, se necesita otro login.

Para usar un endpoint protegido, configura Bearer Token en Bruno o agrega:

```http
Authorization: Bearer TOKEN_DE_ACCESO
```

El servidor vuelve a consultar la cuenta y su cliente al autenticar el token. Un cliente bloqueado o inexistente no puede iniciar sesión ni seguir usando sus tokens. Los cambios de rol y de verificación se consultan desde la base de datos, sin tener que emitir otro token.

Los endpoints públicos no requieren ese encabezado. Si envías un encabezado `Bearer ` con un token inválido, el filtro puede responder `401` incluso en un endpoint público. Para recuperar una contraseña, omite cualquier token de sesión vencido.

## Endpoints

Todas las rutas de esta tabla empiezan con `/api/v1/auth`.

| Método | Ruta | Acceso | Respuesta exitosa |
|---|---|---|---|
| POST | `/register` | Público | `201`, datos de la cuenta |
| POST | `/login` | Público | `200`, datos del cliente y token de acceso |
| POST | `/verify-email` | Público, requiere token de verificación en el cuerpo | `204`, sin cuerpo |
| POST | `/resend-verification` | Bearer válido | `202`, sin cuerpo |
| PATCH | `/password` | Bearer válido y contraseña actual | `204`, sin cuerpo |
| POST | `/forgot-password` | Público | `202`, sin cuerpo |
| POST | `/reset-password` | Público, requiere token de recuperación en el cuerpo | `204`, sin cuerpo |
| POST | `/logout` | Bearer válido | `204`, sin cuerpo |
| POST | `/logout-all` | Bearer válido | `204`, sin cuerpo |

### Registrar una cuenta

```http
POST /api/v1/auth/register
```

```json
{
  "email": "nicolas@example.com",
  "password": "UnaPasswordSegura123",
  "name": "Nicolas"
}
```

Respuesta ilustrativa `201 Created`:

```json
{
  "id": "fd1da669-9308-47e1-9035-5d7ba215ac2c",
  "email": "nicolas@example.com",
  "role": "CUSTOMER",
  "emailVerified": false
}
```

El `id` de esta respuesta pertenece a la cuenta. El registro asigna el rol `CUSTOMER`; el cliente no puede elegir `ADMIN` en el cuerpo de la petición. No inicia sesión automáticamente.

Después del commit se envía el correo de verificación de forma asíncrona. Un `201` confirma el registro, no la entrega del correo. Si SMTP falla, la cuenta permanece creada y puede solicitar un reenvío.

Un email ya registrado en Auth produce `409` con `Email is already registered.`.

### Iniciar sesión

```http
POST /api/v1/auth/login
```

```json
{
  "email": "nicolas@example.com",
  "password": "UnaPasswordSegura123"
}
```

Respuesta ilustrativa `200 OK`:

```json
{
  "customerId": "1948a8b1-26ed-4f18-8670-f7fb476af943",
  "email": "nicolas@example.com",
  "role": "CUSTOMER",
  "accessToken": "TOKEN_DE_ACCESO",
  "tokenType": "Bearer",
  "expiresAt": "2030-01-01T12:30:00Z",
  "emailVerified": false
}
```

`customerId` sirve para consultar los recursos del cliente. La respuesta de login no incluye `accountId`. `expiresAt` es el instante real de caducidad del token emitido, en UTC.

El login está permitido antes de verificar el email. Un email desconocido, contraseña incorrecta o cliente bloqueado/inexistente devuelve el mismo `401`: `Invalid email or password.`.

### Verificar el email

Copia el parámetro `token` del enlace recibido por correo:

```http
POST /api/v1/auth/verify-email
```

```json
{
  "token": "TOKEN_DE_VERIFICACION"
}
```

La respuesta es `204`. Se marca la cuenta como verificada y se eliminan todos sus enlaces de verificación. La confirmación no revoca las sesiones existentes: el mismo token de acceso puede usar el nuevo estado de verificación.

El enlace dura 24 horas y es de un solo uso. Un token desconocido, consumido o vencido devuelve `400` con `Invalid or expired email verification token.`.

Para reenviar el correo, usa `POST /api/v1/auth/resend-verification` con Bearer válido y sin cuerpo. El destino es el email guardado en la cuenta autenticada; no se recibe un destinatario alternativo. Si ya está verificada, responde `202` sin generar otro enlace ni enviar otro correo, siempre sujeto al límite de peticiones.

### Cambiar la contraseña con una sesión abierta

```http
PATCH /api/v1/auth/password
Authorization: Bearer TOKEN_DE_ACCESO
```

```json
{
  "currentPassword": "UnaPasswordSegura123",
  "newPassword": "OtraPasswordSegura456"
}
```

La respuesta es `204`. En la misma transacción se cambia el hash de la contraseña, se revocan todas las sesiones de esa cuenta y se eliminan sus enlaces de recuperación. Esto incluye la sesión que ejecutó el cambio: para continuar, inicia sesión con la contraseña nueva.

La contraseña actual incorrecta produce `401`. Si la nueva coincide con la actual, devuelve `400` con `New password must be different from the current password.`.

### Recuperar una contraseña por correo

Primero solicita el enlace, sin Bearer:

```http
POST /api/v1/auth/forgot-password
```

```json
{
  "email": "nicolas@example.com"
}
```

La respuesta es `202`, tanto si la cuenta existe como si no, sujeto al límite de peticiones. Para un email desconocido no se crea ningún token ni se envía correo. Solicitar el enlace todavía no cambia la contraseña ni cierra las sesiones.

Después, copia el token del enlace recibido:

```http
POST /api/v1/auth/reset-password
```

```json
{
  "token": "TOKEN_DE_RECUPERACION",
  "newPassword": "OtraPasswordSegura456"
}
```

La respuesta es `204`. El enlace dura 15 minutos y es de un solo uso. Al completar el reset se cambia la contraseña, se eliminan todos los enlaces de recuperación de la cuenta y se revocan todas sus sesiones, de forma atómica. No verifica el email ni inicia sesión automáticamente.

Un token desconocido, consumido o vencido devuelve `400` con `Invalid or expired password reset token.`. La nueva contraseña debe diferir de la actual; si coincide, devuelve `400` sin consumir el enlace.

### Cerrar sesiones

`POST /api/v1/auth/logout` con Bearer y sin cuerpo elimina únicamente el token usado en esa petición. Las otras sesiones de la cuenta siguen funcionando.

`POST /api/v1/auth/logout-all` con Bearer y sin cuerpo elimina todos los tokens de acceso de la cuenta autenticada, incluido el actual. No modifica la contraseña ni elimina los enlaces de recuperación o verificación.

Ambos responden `204`. Cualquier petición protegida posterior con un token revocado devuelve `401`. Repetir logout por HTTP con el mismo token también devuelve `401`, porque el filtro lo rechaza antes de llegar al controlador.

## Validación de las peticiones

| Campo | Restricción |
|---|---|
| Email | Obligatorio, formato de email, máximo 255 caracteres |
| Nombre en registro | Obligatorio, máximo 100 caracteres |
| Contraseña en registro y login | Obligatoria, entre 12 y 128 caracteres |
| Contraseña actual y nueva en cambio de contraseña | Obligatorias, entre 12 y 128 caracteres |
| Contraseña nueva en recuperación | Obligatoria, entre 12 y 128 caracteres |
| Token de verificación o recuperación | Obligatorio, máximo 256 caracteres |

Un cuerpo que no cumple las validaciones devuelve `400`. La contraseña se almacena mediante el `PasswordEncoder` PBKDF2 configurado; los tokens se guardan como hashes SHA-256. Los valores originales de los tres tipos de token no son intercambiables.

## Permisos

La verificación del email es una condición adicional al rol, la propiedad del recurso y las reglas de negocio. El registro no habilita acceso a los recursos de otros clientes.

| Operación | CUSTOMER sin verificar | CUSTOMER verificado | ADMIN |
|---|---|---|---|
| Login y recuperación | Permitido | Permitido | Permitido |
| Reenvío, cambio de contraseña y logout | Su propia cuenta con Bearer | Su propia cuenta con Bearer | Su propia cuenta con Bearer |
| Consultar productos | Permitido con Bearer | Permitido con Bearer | Permitido con Bearer |
| Consultar un cliente, sus órdenes, items y pagos | Solo propios | Solo propios | Propios o de otro cliente |
| Crear una orden | `403` | Solo para sí mismo | Para sí mismo u otro cliente; el administrador debe tener email verificado |
| Crear un intento de pago | `403` | Solo sobre una orden propia | Solo sobre una orden propia y con email verificado |
| Agregar/eliminar items, cambiar cantidad, cancelar orden o pago | Solo propios, sujeto al estado del recurso | Solo propios, sujeto al estado del recurso | Propios o de otro cliente, sujeto al estado del recurso |
| Listar todos los clientes o todas las órdenes | `403` | `403` | Permitido |
| Activar/bloquear clientes y modificar productos | `403` | `403` | Permitido |
| Expirar órdenes | `403` | `403` | Permitido |

El antiguo endpoint de reembolso en Order fue eliminado. La nueva entrada es `POST /api/v1/orders/{orderId}/payments/{paymentId}/refunds`, exclusiva de `ADMIN`. Por ahora devuelve `501 Not Implemented`, sin cuerpo ni cambios de estado: el flujo de devolución al proveedor todavía está pendiente.

Los clientes se crean durante el registro mediante la API interna de Customer. No existe un endpoint público para crearlos por separado ni para cambiar el precio de un artículo de una orden. El éxito y fallo del pago se procesan mediante Stripe y reconciliación, no mediante endpoints administrativos.

La exigencia de email verificado se aplica actualmente a crear órdenes y crear intentos de pago, no a todas las operaciones. No existe una excepción de verificación por tener rol `ADMIN`.

## Errores HTTP

| Estado | Causas relevantes en Auth |
|---|---|
| `400` | Validación de campos; enlace inválido, vencido o consumido; nueva contraseña igual a la actual |
| `401` | Credenciales incorrectas; cliente bloqueado/inexistente; acceso protegido sin token, con token inválido, vencido o revocado |
| `403` | Token válido sin el rol, propiedad del recurso o verificación exigidos |
| `409` | Email ya registrado en Auth |
| `429` | Límite de peticiones alcanzado; incluye `Retry-After` en segundos |
| `500` | Error interno; no se expone el detalle técnico |

Los errores gestionados por `GlobalExceptionHandler` siguen esta forma, con valores ilustrativos:

```json
{
  "timestamp": "2030-01-01T12:00:00Z",
  "status": 400,
  "error": "Bad Request",
  "message": "Invalid or expired password reset token.",
  "path": "/api/v1/auth/reset-password"
}
```

Los rechazos de Spring Security y del filtro Bearer pueden devolver `401` o `403` sin este JSON. El cliente debe comprobar el estado HTTP y no asumir que todo error tiene cuerpo.

## Límites de peticiones

| Operación | Límite predeterminado | Agrupación |
|---|---|---|
| Login fallido | 5 fallos en 15 minutos; el siguiente intento se rechaza | Email e IP combinados |
| Registro | 5 peticiones por hora | IP |
| Solicitar recuperación | 3 peticiones cada 15 minutos por email, y 20 cada 15 minutos por IP | Ambos límites se aplican |
| Reenviar verificación | 1 petición por minuto | Cuenta autenticada |
| Usar enlace de recuperación | 10 peticiones por minuto | IP |
| Usar enlace de verificación | 10 peticiones por minuto | IP; contador separado de recuperación |

Un login correcto reinicia sus fallos anteriores. Cuando ya está bloqueado, incluso la contraseña correcta debe esperar. Las solicitudes de login en curso también reservan capacidad; un bloqueo por capacidad en curso puede indicar `Retry-After: 1`. Los errores de infraestructura no consumen fallos de credenciales.

Los demás contadores consumen una petición antes de ejecutar la operación, aunque esta falle. Las peticiones bloqueadas no prolongan la ventana. La recuperación cuenta los emails conocidos y desconocidos por igual; su contador de IP se consume antes de evaluar el de email. Los cuerpos rechazados por validación no llegan al contador del controlador.

Se utiliza `getRemoteAddr()`; no se confía directamente en `X-Forwarded-For`. Los contadores son locales a cada instancia y se pierden al reiniciar la aplicación. La normalización de email del contador no implica normalización de las credenciales almacenadas.

Propiedades disponibles, con sus valores predeterminados:

```properties
app.auth.rate-limit.max-login-failures=5
app.auth.rate-limit.login-window=15m
app.auth.rate-limit.max-registration-requests=5
app.auth.rate-limit.registration-window=1h
app.auth.rate-limit.max-recovery-requests=3
app.auth.rate-limit.recovery-window=15m
app.auth.rate-limit.max-recovery-requests-per-ip=20
app.auth.rate-limit.max-verification-resends=1
app.auth.rate-limit.verification-resend-window=1m
app.auth.rate-limit.max-token-attempts=10
app.auth.rate-limit.token-attempt-window=1m
app.auth.rate-limit.cleanup-interval=60000
```

## Caducidad y limpieza de tokens

| Tipo | Duración | Uso |
|---|---|---|
| Acceso | 30 minutos | Varias peticiones hasta caducar o ser revocado |
| Verificación | 24 horas | Una confirmación; elimina los enlaces de verificación de esa cuenta |
| Recuperación | 15 minutos | Un reset; elimina los enlaces de recuperación y las sesiones de esa cuenta |

La caducidad se valida en cada operación: si `ahora >= expiresAt`, el token ya no sirve, aunque su fila siga en la base de datos.

`AuthTokenCleanupScheduler` inicia la limpieza una hora después del arranque y la repite una hora después de terminar cada ejecución. El servicio usa un mismo instante y una sola transacción para eliminar los tres tipos con `expiresAt <= instanteEvaluado`. Conserva las cuentas y los tokens vigentes; si una eliminación falla, revierte las otras.

```properties
app.auth.token-cleanup.initial-delay=3600000
app.auth.token-cleanup.fixed-delay=3600000
```

Estos intervalos se expresan en milisegundos en los valores predeterminados. La limpieza de contadores de peticiones es independiente de la limpieza de tokens en PostgreSQL.

## Correo local con Mailpit

Para levantar también PostgreSQL, la API y Stripe CLI, consulta [Entorno local](local-environment.md).

Con Docker Desktop iniciado, desde la raíz del proyecto ejecuta:

```bash
docker compose -f compose.mailpit.yaml up -d
```

La bandeja está en `http://localhost:8025`. La aplicación envía por SMTP a `localhost:1025`. No se requiere registrar una cuenta en Mailpit y los correos quedan capturados localmente.

La configuración está en `src/main/resources/password-reset.properties` y `src/main/resources/email-verification.properties`:

```properties
spring.mail.host=localhost
spring.mail.port=1025
app.auth.password-reset.from=no-reply@orders-demo.local
app.auth.password-reset.url=http://localhost:3000/reset-password
app.auth.email-verification.from=no-reply@orders-demo.local
app.auth.email-verification.url=http://localhost:3000/verify-email
```

Las URLs del correo apuntan a futuras pantallas de frontend, no a los endpoints POST. Hasta implementar esas pantallas, copia `token` del enlace y envíalo con Bruno al endpoint correspondiente. Abrir el enlace en el navegador no confirma ni restablece nada por sí solo.

El correo sale de forma asíncrona después del commit. Si no aparece, revisa que Mailpit esté iniciado y que el host/puerto SMTP coincidan. Cambiar el puerto web `8025` no cambia el SMTP `1025`. Esta configuración de Mailpit no persiste los correos entre reinicios.

Para detenerlo y eliminar su contenedor local:

```bash
docker compose -f compose.mailpit.yaml down
```

## Pruebas del recorrido completo

`src/test/java/com/orders/messages/orders_demo/app/auth/internal/AuthLifecycleIntegrationTest.java` usa MockMvc con filtros de seguridad y contenedores propios de PostgreSQL y Mailpit. El envío SMTP es real y la lectura de los mensajes usa la API HTTP de Mailpit. No requiere levantar manualmente los contenedores.

Los dos recorridos cubiertos son:

1. Registro, correo de verificación, confirmación, login, consulta del cliente propio, logout y rechazo del token revocado.
2. Registro y login, correo de recuperación, reset, rechazo de contraseña y sesión anteriores, rechazo de reutilización del enlace y conservación de la contraseña nueva.

El test espera de forma acotada el envío asíncrono y busca por destinatario y asunto. Extrae el token del texto del correo, sin consultar su hash en la base de datos ni abrir el frontend.

```bash
./mvnw -Dtest=AuthLifecycleIntegrationTest test
```

Para ejecutar toda la suite:

```bash
./mvnw clean test
```
