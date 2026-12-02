package com.bolsadeploy.deployment;

import com.bolsadeploy.infrastructure.ssh.CommandResult;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Etapa 2 — Dependencias del sistema.
 *
 * Instala por apt (idempotente, sin prompts) únicamente lo que falte en el VPS:
 * utilidades base, PHP >= 8.2 + extensiones faltantes, MySQL, Nginx, Node.js 22 LTS,
 * Composer 2+, Supervisor y —opcional— Redis.
 */
public class DependenciasStage implements DeploymentStage {

    private static final Pattern PATRON_COMPOSER = Pattern.compile(
            "Composer\\s+(?:version\\s+)?(\\d+)\\.(\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PATRON_ANSI = Pattern.compile("\\u001B\\[[;\\d]*[ -/]*[@-~]");

    @Override
    public String id() {
        return "dependencias";
    }

    @Override
    public String nombre() {
        return "Dependencias del sistema (PHP, MySQL, Nginx, Node)";
    }

    @Override
    public boolean yaCumplida(DeploymentContext ctx) {
        try {
            boolean phpOk = "true".equals(ctx.valores.get("phpInstalado"))
                    && compara(ctx.valores.getOrDefault("phpVersion", "0"), "8.2") >= 0
                    && ctx.valores.getOrDefault("phpExtensionesFaltantes", "").isBlank();
            boolean nodeOk = "true".equals(ctx.valores.get("nodeInstalado"))
                    && compara(ctx.valores.getOrDefault("nodeVersion", "v0"), "v22") >= 0;
            boolean mysqlOk = "true".equals(ctx.valores.get("mysqlInstalado"))
                    || ctx.ejecutar(
                    "systemctl list-unit-files --no-pager 2>/dev/null | grep -c '^" + ctx.servicioMysql() + "\\.service'",
                    30).primeraLinea().trim().equals("1");
            boolean nginxOk = "true".equals(ctx.valores.get("nginxInstalado"));
            boolean composerOk = "true".equals(ctx.valores.get("composerVersionOk"));
            if (!composerOk && "true".equals(ctx.valores.get("composerInstalado"))) {
                String c = ctx.ejecutar("composer --version 2>/dev/null | head -1", 30).primeraLinea().trim();
                composerOk = versionMayorComposer(c) >= 2;
                ctx.valores.put("composerVersionOk", String.valueOf(composerOk));
            }
            boolean gitOk = "true".equals(ctx.valores.get("gitInstalado"));
            boolean supervisorOk = "true".equals(ctx.valores.get("supervisorInstalado"));
            boolean redisOk = !ctx.instalarRedis
                    || "active".equals(ctx.ejecutar("systemctl is-active redis-server 2>/dev/null || true", 15).primeraLinea().trim());
            return phpOk && nodeOk && mysqlOk && nginxOk && composerOk && gitOk && supervisorOk && redisOk;
        } catch (StageException e) {
            return false;
        }
    }

    @Override
    public void ejecutar(DeploymentContext ctx) throws StageException {
        String objetivo = ctx.phpObjetivo();
        ctx.log("  Ubuntu " + ctx.valores.getOrDefault("soVersion", "?") + " → objetivo PHP " + objetivo);

        // -------------------------------------------------- Paquetes base
        ctx.log("  Actualizando índices de paquetes…");
        ctx.exigirExito(aptCmd(ctx, "apt-get update -y"), 600, "apt-get update");
        ctx.exigirExito(aptCmd(ctx, "apt-get install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold "
                + "curl wget git unzip zip ca-certificates gnupg lsb-release software-properties-common acl"),
                600, "Instalación de utilidades base");

        // ---------------------------------------------------------------- PHP
        instalarPhp(ctx, objetivo);

        // --------------------------------------------------------------- MySQL
        if (!"true".equals(ctx.valores.get("mysqlInstalado"))) {
            CommandResult r = ctx.ejecutar("systemctl list-unit-files --no-pager 2>/dev/null | grep -c '^"
                    + ctx.servicioMysql() + "\\.service'", 30);
            if (!"1".equals(r.primeraLinea().trim())) {
                ctx.log("  Instalando MySQL Server…");
                ctx.exigirExito(aptCmd(ctx, "apt-get install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold mysql-server"),
                        900, "Instalación de MySQL Server");
            }
        }
        ctx.exigirExito(ctx.sudo("systemctl enable --now " + ctx.servicioMysql()), 120,
                "Activación del servicio " + ctx.servicioMysql());
        ctx.valores.put("mysqlInstalado", "true");
        ctx.ok("MySQL (" + ctx.servicioMysql() + ") activo");

        // -------------------------------------------------------------- Nginx
        if (!"true".equals(ctx.valores.get("nginxInstalado"))) {
            ctx.log("  Instalando Nginx…");
            ctx.exigirExito(aptCmd(ctx, "apt-get install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold nginx"),
                    600, "Instalación de Nginx");
        }
        ctx.exigirExito(ctx.sudo("systemctl enable --now nginx"), 120, "Activación de Nginx");
        ctx.valores.put("nginxInstalado", "true");
        ctx.ok("Nginx activo");

        // ------------------------------------------------------- Node.js 22
        String node = ctx.ejecutar("node -v 2>/dev/null", 30).primeraLinea().trim();
        int mayorNode = (int) aEntero(node);
        if (mayorNode < 22) {
            ctx.log("  Instalando Node.js 22 LTS (repositorio firmado de NodeSource)…");
            ctx.exigirExito(ctx.sudo("mkdir -p /etc/apt/keyrings"), 30, "Creación de /etc/apt/keyrings");
            ctx.exigirExito("curl -fsSL https://deb.nodesource.com/gpgkey/nodesource-repo.gpg.key "
                    + "| " + ctx.sudo("gpg --dearmor --yes -o /etc/apt/keyrings/nodesource.gpg"), 180,
                    "Descarga de la clave GPG de NodeSource");
            ctx.exigirExito(ctx.sudo("sh -c 'echo \"deb [signed-by=/etc/apt/keyrings/nodesource.gpg] "
                    + "https://deb.nodesource.com/node_22.x nodistro main\" > /etc/apt/sources.list.d/nodesource.list'"),
                    30, "Registro del repositorio de Node 22");
            ctx.exigirExito(aptCmd(ctx, "apt-get update -y"), 600, "apt-get update (tras añadir NodeSource)");
            ctx.exigirExito(aptCmd(ctx, "apt-get install -y nodejs"), 900, "Instalación de Node.js");
        }
        String nodeFinal = ctx.ejecutar("node -v 2>/dev/null", 30).primeraLinea().trim();
        if (aEntero(nodeFinal) < 22) {
            throw new StageException(StageException.Tipo.FATAL,
                    "Node.js quedó en " + (nodeFinal.isBlank() ? "(sin instalar)" : nodeFinal)
                            + "; se necesitaba v22 o superior para compilar Vite 7.");
        }
        ctx.valores.put("nodeInstalado", "true");
        ctx.valores.put("nodeVersion", nodeFinal);
        ctx.ok("Node.js " + nodeFinal);

        // ------------------------------------------------------------ Composer 2+
        String composer = leerVersionComposer(ctx);
        int mayorComposer = versionMayorComposer(composer);
        if (mayorComposer < 2) {
            ctx.log("  Instalando Composer 2…");
            if (composer.isBlank()) {
                ctx.ejecutar(aptCmd(ctx, "apt-get install -y composer"), 600);
                composer = leerVersionComposer(ctx);
                mayorComposer = versionMayorComposer(composer);
            }
            // Si apt instaló Composer 1 o no estaba en apt, descargar binario oficial Composer 2
            if (mayorComposer < 2) {
                ctx.log("  Actualizando a Composer 2 oficial…");
                ctx.exigirExito("curl -fsSL https://getcomposer.org/installer -o /tmp/composer-setup.php"
                        + " && " + ctx.sudo("php /tmp/composer-setup.php --2 --install-dir=/usr/local/bin --filename=composer")
                        + " ; rm -f /tmp/composer-setup.php", 300, "Instalación oficial de Composer 2");
                composer = leerVersionComposer(ctx);
                mayorComposer = versionMayorComposer(composer);
            }
        }
        if (mayorComposer < 2) {
            throw new StageException(StageException.Tipo.FATAL,
                    "Composer 2 no está disponible (detectado: '"
                            + (composer.isBlank() ? "nada" : composer) + "'). Laravel 12 lo requiere.");
        }
        ctx.valores.put("composerInstalado", "true");
        ctx.valores.put("composerVersionOk", "true");
        ctx.ok(composer);

        // ---------------------------------------------------------- Supervisor
        if (!"true".equals(ctx.valores.get("supervisorInstalado"))) {
            ctx.log("  Instalando Supervisor (colas de Laravel)…");
            ctx.exigirExito(aptCmd(ctx, "apt-get install -y supervisor"), 600, "Instalación de Supervisor");
        }
        ctx.exigirExito(ctx.sudo("systemctl enable --now supervisor"), 120, "Activación de Supervisor");
        ctx.valores.put("supervisorInstalado", "true");
        ctx.ok("Supervisor activo");

        // ------------------------------------------------------ Redis (opcional)
        String verPhp = ctx.valores.getOrDefault("phpVersion", objetivo);
        if (ctx.instalarRedis) {
            ctx.log("  Instalando Redis (opcional)…");
            CommandResult redis = ctx.ejecutar(aptCmd(ctx, "apt-get install -y redis-server"), 600);
            if (redis.exito()) {
                ctx.ejecutar(ctx.sudo("systemctl enable --now redis-server"), 120);
                ctx.valores.put("redisInstalado", "true");
                ctx.ok("Redis activo");
            } else {
                ctx.valores.put("redisInstalado", "false");
                ctx.log("  [!] Redis no se pudo instalar; se mantendrán colas/caché en base de datos (válido).");
            }
            CommandResult extRedis = ctx.ejecutar(aptCmd(ctx, "apt-get install -y php" + verPhp + "-redis"), 300);
            if (!extRedis.exito()) {
                ctx.ejecutar(aptCmd(ctx, "apt-get install -y php-redis"), 300);
            }
        }

        // ----------------------------- Extensiones PHP verificadas (auto-instala faltantes)
        String faltantes = extensionesPhpFaltantes(ctx);
        if (!faltantes.isBlank()) {
            ctx.log("  [i] Instalando extensiones PHP faltantes (" + faltantes + ") para PHP " + verPhp + "…");
            instalarExtensionesFaltantes(ctx, verPhp, faltantes);
            faltantes = extensionesPhpFaltantes(ctx);
        }
        ctx.valores.put("phpExtensionesFaltantes", faltantes);
        if (!faltantes.isBlank()) {
            throw new StageException(StageException.Tipo.FATAL,
                    "Faltan extensiones PHP obligatorias: " + faltantes + ". No se puede continuar.");
        }
        ctx.ok("Extensiones PHP verificadas (pdo_mysql, mbstring, xml, curl, zip, gd, bcmath, intl…)");
    }

    // ------------------------------------------------------------------
    // Helpers públicos/paquete testeables
    // ------------------------------------------------------------------

    /**
     * Extrae la versión mayor de la salida de {@code composer --version}.
     * Soporta formatos como {@code "Composer version 2.10.3 2026-08-27 ..."},
     * {@code "Composer 2.7.1 ..."}, salidas con códigos ANSI y futuras versiones 3+.
     */
    static int versionMayorComposer(String salida) {
        if (salida == null || salida.isBlank()) {
            return 0;
        }
        String limpia = PATRON_ANSI.matcher(salida).replaceAll("").trim();
        Matcher m = PATRON_COMPOSER.matcher(limpia);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    /** Mapea nombres de extensiones PHP cargadas a los paquetes apt correspondientes. */
    static List<String> paquetesAptParaExtensiones(String verPhp, String csvFaltantes) {
        Set<String> pkgs = new LinkedHashSet<>();
        if (csvFaltantes == null || csvFaltantes.isBlank()) {
            return List.of();
        }
        String prefijo = (verPhp != null && !verPhp.isBlank()) ? "php" + verPhp + "-" : "php-";
        for (String raw : csvFaltantes.split(",")) {
            String ext = raw.trim().toLowerCase();
            if (ext.isEmpty()) continue;
            switch (ext) {
                case "pdo_mysql", "mysqli" -> pkgs.add(prefijo + "mysql");
                case "pdo_pgsql", "pgsql" -> pkgs.add(prefijo + "pgsql");
                case "pdo_sqlite", "sqlite3" -> pkgs.add(prefijo + "sqlite3");
                case "mbstring", "xml", "curl", "zip", "gd", "bcmath", "intl" -> pkgs.add(prefijo + ext);
                case "fileinfo", "tokenizer" -> pkgs.add(prefijo + "common");
                default -> pkgs.add(prefijo + ext);
            }
        }
        return new ArrayList<>(pkgs);
    }

    // ------------------------------------------------------------------

    private String leerVersionComposer(DeploymentContext ctx) throws StageException {
        return ctx.ejecutar("COMPOSER_ALLOW_SUPERUSER=1 composer --version --no-ansi 2>/dev/null | head -1", 40)
                .primeraLinea().trim();
    }

    private String extensionesPhpFaltantes(DeploymentContext ctx) throws StageException {
        return ctx.ejecutar(
                "php -r '$n=[\"pdo_mysql\",\"mbstring\",\"xml\",\"curl\",\"zip\",\"gd\",\"bcmath\",\"intl\",\"fileinfo\",\"tokenizer\"];"
                        + "$f=[];foreach($n as $e){if(!extension_loaded($e)){$f[]=$e;}}echo implode(\",\",$f);'", 60)
                .primeraLinea().trim();
    }

    private void instalarExtensionesFaltantes(DeploymentContext ctx, String verPhp, String faltantes)
            throws StageException {
        List<String> pkgs = paquetesAptParaExtensiones(verPhp, faltantes);
        if (!pkgs.isEmpty()) {
            CommandResult r = ctx.ejecutar(aptCmd(ctx, "apt-get install -y " + String.join(" ", pkgs)), 600);
            if (!r.exito()) {
                // Reintentar con nombres genéricos php-<ext> si php<ver>-<ext> no existe en esta versión de Ubuntu
                List<String> genericos = paquetesAptParaExtensiones("", faltantes);
                ctx.ejecutar(aptCmd(ctx, "apt-get install -y " + String.join(" ", genericos)), 600);
            }
            // Recargar PHP-FPM para que cargue las extensiones recién instaladas
            String fpm = ctx.valores.getOrDefault("phpFpmService", "php" + verPhp + "-fpm");
            ctx.ejecutar(ctx.sudo("systemctl reload " + fpm + " 2>/dev/null || systemctl restart " + fpm + " 2>/dev/null || true"), 60);
        }
    }

    private void instalarPhp(DeploymentContext ctx, String objetivo) throws StageException {
        String instalado = ctx.valores.getOrDefault("phpInstalado", "false");
        String version = ctx.valores.getOrDefault("phpVersion", "");
        boolean suficiente = "true".equals(instalado) && compara(version, "8.2") >= 0;

        if (suficiente && compara(version, objetivo) >= 0) {
            ctx.log("  PHP " + version + " ya instalado; no se modifica.");
            return;
        }
        if (suficiente) {
            ctx.log("  PHP " + version + " instalado y compatible; no se modifica.");
            return;
        }

        String codename = ctx.valores.getOrDefault("codename", "");
        if ("22.04".equals(ctx.valores.getOrDefault("soVersion", ""))) {
            ctx.log("  Añadiendo PPA ondrej/php (Ubuntu 22.04 trae PHP 8.1)…");
            ctx.exigirExito(ctx.sudo("add-apt-repository -y ppa:ondrej/php"), 600,
                    "Adición del PPA ondrej/php");
            ctx.exigirExito(aptCmd(ctx, "apt-get update -y"), 600,
                    "apt-get update (tras PPA PHP)");
        }

        String paquetes = "php" + objetivo + "-fpm php" + objetivo + "-cli php" + objetivo + "-mysql "
                + "php" + objetivo + "-mbstring php" + objetivo + "-xml php" + objetivo + "-curl "
                + "php" + objetivo + "-zip php" + objetivo + "-gd php" + objetivo + "-bcmath "
                + "php" + objetivo + "-intl php" + objetivo + "-sqlite3";
        ctx.log("  Instalando " + paquetes + "…");
        CommandResult instPhp = ctx.ejecutar(aptCmd(ctx,
                "apt-get install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold " + paquetes), 900);
        if (!instPhp.exito()) {
            // Fallback en Ubuntu 26.04+ donde el PHP oficial del repo puede ser php8.4 / metapaquete php-fpm
            ctx.log("  [i] Paquetes php" + objetivo + "-* no disponibles; instalando versión PHP oficial de Ubuntu…");
            String genericos = "php-fpm php-cli php-mysql php-mbstring php-xml php-curl php-zip php-gd php-bcmath php-intl php-sqlite3";
            ctx.exigirExito(aptCmd(ctx,
                    "apt-get install -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold " + genericos),
                    900, "Instalación de PHP oficial");
        }

        ctx.ejecutar(ctx.sudo("update-alternatives --set php /usr/bin/php" + objetivo + " 2>/dev/null || true"), 60);

        String versionFinal = ctx.ejecutar("php -r 'echo PHP_VERSION;' 2>/dev/null", 60).primeraLinea().trim();
        if (versionFinal.isBlank() || compara(versionFinal, "8.2") < 0) {
            throw new StageException(StageException.Tipo.FATAL,
                    "PHP quedó en '" + (versionFinal.isBlank() ? "sin versión" : versionFinal)
                            + "' tras la instalación; se requiere PHP 8.2 o superior.");
        }
        String vCorta = versionFinal.split("\\.")[0] + "." + versionFinal.split("\\.")[1];
        ctx.valores.put("phpInstalado", "true");
        ctx.valores.put("phpVersion", vCorta);
        ctx.valores.put("phpFpmService", "php" + vCorta + "-fpm");
        ctx.valores.put("socketFpm", "unix:/run/php/php" + vCorta + "-fpm.sock");
        ctx.ok("PHP " + versionFinal + " instalado");
        ctx.log("  codename detectado: " + codename);
    }

    private static String aptCmd(DeploymentContext ctx, String comandoApt) {
        return ctx.sudo("env DEBIAN_FRONTEND=noninteractive " + comandoApt);
    }

    private static int compara(String a, String b) {
        try {
            String[] pa = (a == null ? "" : a).replace("v", "").split("\\.");
            String[] pb = (b == null ? "" : b).replace("v", "").split("\\.");
            for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
                int va = i < pa.length ? Integer.parseInt(pa[i].replaceAll("[^0-9]", "")) : 0;
                int vb = i < pb.length ? Integer.parseInt(pb[i].replaceAll("[^0-9]", "")) : 0;
                if (va != vb) {
                    return Integer.compare(va, vb);
                }
            }
            return 0;
        } catch (Exception e) {
            return -1;
        }
    }

    private static long aEntero(String s) {
        try {
            return Long.parseLong(s.replace("v", "").split("\\.")[0]);
        } catch (Exception e) {
            return 0;
        }
    }
}
