package com.example.allowallrotations;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;
import de.robv.android.xposed.XposedHelpers;

public class Main implements IXposedHookLoadPackage {

    private static volatile int sAllowAllRotationsId = -2; // -2 = 未初始化, -1 = 未找到

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) throws Throwable {
        if (!lpparam.packageName.equals("android")) return;

        XposedHelpers.findAndHookMethod(
                "android.content.res.Resources",
                lpparam.classLoader,
                "getBoolean",
                int.class,
                new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.args == null || param.args.length == 0 || param.args[0] == null) {
                            return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                        }

                        int resId;
                        try {
                            resId = (int) param.args[0];
                        } catch (ClassCastException e) {
                            return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                        }

                        if (sAllowAllRotationsId == -2) {
                            synchronized (Main.class) {
                                if (sAllowAllRotationsId == -2) {
                                    sAllowAllRotationsId = -1;
                                    try {
                                        Object resources = param.thisObject;
                                        if (resources != null) {
                                            int id = (int) XposedHelpers.callMethod(
                                                    resources,
                                                    "getIdentifier",
                                                    "config_allowAllRotations",
                                                    "bool",
                                                    "android"
                                            );
                                            if (id != 0) {
                                                sAllowAllRotationsId = id;
                                            }
                                        }
                                    } catch (Throwable t) {
                                        XposedBridge.log("AllowAllRotations: getIdentifier failed: " + t.getMessage());
                                        sAllowAllRotationsId = -1;
                                    }
                                }
                            }
                        }

                        if (sAllowAllRotationsId > 0 && resId == sAllowAllRotationsId) {
                            return true;
                        }

                        return XposedBridge.invokeOriginalMethod(param.method, param.thisObject, param.args);
                    }
                }
        );
    }
}
