package com.nzt.edt.extdumper;

import static com.nzt.edt.extdumper.GenerateDumpHandler.lookupService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.emf.ecore.EObject;

import com._1c.g5.v8.dt.export.IExportFileSupport;
import com._1c.g5.v8.dt.export.IExportOperationFactory;
import org.osgi.framework.FrameworkUtil;
import com._1c.g5.v8.dt.platform.services.core.infobases.IInfobaseAccessManager;
import com._1c.g5.v8.dt.platform.services.core.infobases.InfobaseAccessType;
import com._1c.g5.v8.dt.platform.services.core.infobases.IInfobaseAssociationManager;
import com._1c.g5.v8.dt.platform.services.core.runtimes.environments.IResolvableRuntimeInstallationManager;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.ILaunchableRuntimeComponent;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.IRuntimeComponentManager;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.IThickClientLauncher;
import com._1c.g5.v8.dt.platform.services.core.runtimes.execution.RuntimeExecutionArguments;
import com._1c.g5.v8.dt.platform.services.model.AppArch;
import com._1c.g5.v8.dt.platform.version.IRuntimeVersionSupport;

final class BuiltInDump {
    private static final String THICK_CLIENT =
        "com._1c.g5.v8.dt.platform.services.core.componentTypes.ThickClient";

    private BuiltInDump() {}

    static void export(IProject project, EObject object, String name, boolean report,
            Path destination, IProgressMonitor monitor) throws Exception {
        Path staging = Files.createTempDirectory(destination.getParent(), ".extdumper-");
        try {
            var version = service(IRuntimeVersionSupport.class).getRuntimeVersion(project);
            var factory = service(IExportOperationFactory.class);
            var fileSupport = service(IExportFileSupport.class);
            var status = factory.createExportOperation(staging, version, object).run(monitor);
            if (monitor.isCanceled()) {
                throw new OperationCanceledException();
            }
            if (!status.isOK()) {
                throw new CoreException(status);
            }
            Path root = staging.resolve(fileSupport.getOutputPath(object, version));
            ExternalObjectXml.convert(root, name, report);

            Path binary = staging.resolve(report ? "result.erf" : "result.epf");
            compile(project, root, binary, monitor);
            if (monitor.isCanceled()) {
                throw new OperationCanceledException();
            }
            if (!Files.isRegularFile(binary) || Files.size(binary) == 0) {
                throw new IOException("Конфигуратор не создал файл " + binary.getFileName());
            }
            Files.move(binary, destination, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            try (var files = Files.walk(staging)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(path);
                }
            } catch (IOException cleanupError) {
                Activator.logError("Не удалось удалить каталог выгрузки " + staging, cleanupError);
            }
        }
    }

    private static void compile(IProject project, Path root, Path binary,
            IProgressMonitor monitor) throws Exception {
        var association = service(IInfobaseAssociationManager.class).getAssociation(project);
        var infobase = association.map(item -> item.getDefaultInfobase())
            .orElseThrow(() -> new IOException("В EDT не задана основная информационная база проекта."));
        var access = service(IInfobaseAccessManager.class);
        var settings = access.resolveSettings(infobase);
        var installation = access.loadSelectedInstallation(project, infobase);
        var runtime = installation.isPresent() ? installation.get()
            : service(IResolvableRuntimeInstallationManager.class)
                .resolveByProjectAndInfobase("com._1c.g5.v8.dt.platform.services.core.runtimeType.EnterprisePlatform",
                    project, infobase, InfobaseAccessType.UPDATE);
        var arch = infobase.getAppArch() == null ? AppArch.AUTO : infobase.getAppArch();
        var executor = service(IRuntimeComponentManager.class).resolveExecutor(
            ILaunchableRuntimeComponent.class, IThickClientLauncher.class,
            runtime.resolve(List.of(THICK_CLIENT), arch), THICK_CLIENT);
        var arguments = new RuntimeExecutionArguments();
        arguments.setAccess(settings.access());
        arguments.setUsername(settings.userName());
        arguments.setPassword(settings.password());
        arguments.setAdditionalInfobaseParameters(settings.additionalProperties());
        arguments.setDisableStartupMessages(true);
        arguments.setMonitor(monitor);
        executor.getExecutor().convertXmlExternalToBinary(
            executor.getComponent(), infobase, arguments, root, binary);
    }

    private static <T> T service(Class<T> type) throws Exception {
        T registered = lookupService(type);
        if (registered != null) {
            return registered;
        }
        // EDT wires its XML exporter and runtime internals in the platform services injector.
        var bundle = FrameworkUtil.getBundle(IRuntimeComponentManager.class);
        var platform = bundle.loadClass(
            "com._1c.g5.v8.dt.internal.platform.services.core.PlatformServicesCore");
        var getInjector = platform.getDeclaredMethod("getInjector");
        if (!getInjector.trySetAccessible()) {
            throw new IOException("Сервис EDT недоступен: " + type.getSimpleName());
        }
        var activator = platform.getMethod("getDefault").invoke(null);
        var injector = getInjector.invoke(activator);
        var getInstance = getInjector.getReturnType().getMethod("getInstance", Class.class);
        return type.cast(getInstance.invoke(injector, type));
    }
}
