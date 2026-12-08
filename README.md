# Grabadora para Android (APK)

Graba en el móvil (aunque bloquees la pantalla), sube el audio a **Drive › conversaciones** y crea al lado un Google Doc con el resumen ejecutivo de Gemini al estilo de Meet: resumen, decisiones, próximos pasos y transcripción.

## Cómo funciona
- **La app Android** graba en segundo plano con una notificación ("Detener y enviar") y manda el audio a tu Apps Script.
- **El Apps Script** (`Code.gs`, en tu cuenta de Google) guarda el audio en Drive, se lo pasa a Gemini y crea el documento.
- Si no hay conexión, la grabación queda guardada en el móvil y la app ofrece **Reintentar envío**.

## 1. Preparar el Apps Script (una vez, desde el ordenador)
1. Saca una clave de Gemini en https://aistudio.google.com/apikey.
2. En https://script.google.com crea un **Nuevo proyecto** y pega `Code.gs`.
3. **Configuración del proyecto › Propiedades del script**: añade `GEMINI_API_KEY` con tu clave.
4. En el editor, ejecuta la función **configurar**, acepta los permisos y copia **TU TOKEN** del registro.
5. **Implementar › Nueva implementación › Aplicación web**. Ejecutar como **Yo**; acceso **Cualquier usuario**. Copia la URL que termina en `/exec`.

## 2. Compilar el APK gratis con GitHub
1. Crea una cuenta en https://github.com y un repositorio nuevo **público** llamado `grabadora`.
2. Descomprime este zip y, desde el ordenador, arrastra todo su contenido a **Add file › Upload files**. Después pulsa **Commit changes**.
3. Si la carpeta oculta `.github` no se ha subido, crea el flujo a mano: **Actions › set up a workflow yourself**, pega el contenido de `.github/workflows/build.yml` y haz commit.
4. Abre la pestaña **Actions**. Cuando la compilación salga en verde (unos 5 min), ve a **Releases** y descarga **Grabadora.apk** desde el móvil.

## 3. Instalar en el móvil
1. Abre `Grabadora.apk`. Android pedirá permitir "instalar apps desconocidas" para el navegador: acéptalo.
2. Abre la app y concede **micrófono** y **notificaciones**.
3. Pulsa ⚙, pega la URL `/exec` y el token, y pulsa **Guardar y probar**.

## Uso
- Botón rojo: grabar o detener. Al detener, la app envía la grabación sola.
- Botón derecho: pausa. Botón izquierdo: subir un audio que ya tengas en el móvil.
- Puedes salir de la app o bloquear el móvil mientras graba o envía. Usa la notificación para volver o detener.
- Calidad: AAC mono a 32 kbps, unos 14 MB por hora. El límite práctico ronda las 2,5 horas por grabación.

## Problemas
- **Token incorrecto**: vuelve a copiar el token del registro de `configurar`.
- **Respuesta inesperada**: usa la URL `/exec` y revisa que el acceso sea "Cualquier usuario".
- **Modelo no encontrado**: añade la propiedad `GEMINI_MODEL` con un modelo vigente de https://ai.google.dev/gemini-api/docs/models.
- Si algunos móviles (Xiaomi, Huawei, Samsung con ahorro agresivo) cortan la app, ponla en **Batería › Sin restricciones**.
