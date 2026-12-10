package io.github.nicochanyo.c17fpoverlap;

import android.animation.Animator;
import android.animation.TimeInterpolator;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.service.notification.StatusBarNotification;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Resolves SystemUIPlugin (com.oplus.systemui.plugins) obfuscated classes, fields, and
 * methods across ColorOS 17 builds using unobfuscated View topology, structurally
 * validated candidate probing, and a pure-Java DEX class index fallback.
 */
final class PluginCompatResolver {
    private static final String[] PKG_SCAN_PREFIXES = new String[]{
            "com.oplus.systemui.plugins.r8.",
            "com.oplus.systemui.plugins.shared.template.section.media.",
            "com.oplus.systemui.plugins.seedling.",
            "com.heytap.log."
    };

    private static final Map<ClassLoader, PluginSymbols> CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private PluginCompatResolver() {
    }

    interface Predicate<T> {
        boolean test(T item);
    }

    static final class PluginSymbols {
        Class<?> cardBgViewCls;
        Class<?> gradOverlayViewCls;
        Field gradDrawableField;
        Class<?> gradDrawableCls;
        Method gradDrawableResizeMethod;
        Field gradTripleField;
        Field gradPathField;
        Field gradRectField;

        Class<?> instantContainerCls;
        Method instantUpdateBgMethod;
        Method instantViewGetter;
        Field instantViewFallbackField;

        Class<?> cardViewCls;
        Method cardViewBindMethod;
        Method cardViewResetMethod;

        Class<?> capsuleContainerCls;
        Field capsuleListField;
        Method capsuleUpdateMethod;

        Class<?> cardContainerCls;
        Field cardListField;

        Class<?> backgroundHelperCls;
        Method backgroundHelperMethod;

        Class<?> animFragmentCls;
        Method animFragmentBuildMethod;
        Field animFragmentTargetField;
        Field animFragmentInterpField;
        Field animFragmentStartField;
        Field animFragmentEndField;

        Class<?> sceneBuilderCls;
        Method sceneBuilderDelayMethod;

        Class<?> mediaBgViewCls;
        Field mediaBgLightField;
        Class<?> multiLightCls;

        Class<?> pageBgViewCls;
        Field pageBgWrapperField;
        Field pageWrapperLightField;

        Class<?> lightEffectMgrCls;
        Method lightEffectUpdateMethod;

        Class<?> sysUiStateHelperCls;
        Field sysUiStateSingletonField;
        Method sysUiStatePanAodMethod;

        Class<?> liveAlertRuleMgrCls;
        Method liveAlertRuleMethod;

        Class<?> mediaMiniSectionCls;
        Field mediaMiniVmField;
        Field mediaMiniContainerField;
        Field mediaMiniLightField;
        Method mediaMiniApplyMethod;
        Method mediaMiniBindMethod;

        Class<?> mediaPlayerSectionCls;
        Field mediaPlayerBgField;
        Field mediaPlayerVmField;
        Method mediaPlayerSyncStaticMethod;
        Method mediaPlayerSyncInstanceMethod;
        Method mediaPlayerSeekColorMethod;
        Method mediaPlayerBindMethod;

        Class<?> mediaMultiCardCls;
        Field mediaMultiVpField;
        Field mediaMultiAdapterField;
        Method mediaMultiSyncMethod;
        Method mediaMultiBindMethod;

        Class<?> mediaMultiAdapterCls;
        Method mediaMultiAdapterGetItemMethod;
        Method mediaMultiAdapterSubmitMethod;
        Field mediaMultiVhSectionField;

        Class<?> blurRadiusHelperCls;

        String resolutionSummary;
    }

    static PluginSymbols resolve(ClassLoader pluginCl, ConfigStore.HookConfig cfg) {
        if (pluginCl == null) {
            return new PluginSymbols();
        }
        synchronized (CACHE) {
            PluginSymbols cached = CACHE.get(pluginCl);
            if (cached != null) {
                return cached;
            }
        }

        PluginSymbols sym = new PluginSymbols();
        StringBuilder summary = new StringBuilder();

        // Tier 1: Unobfuscated View classes & field-type topology (zero DEX scanning)
        resolveTier1(pluginCl, sym);

        // Tier 2: Structurally validated candidates (old C17 names first, then 17.0.2.301 r8 names)
        List<String> unresolvedSlots = resolveTier2(pluginCl, sym);

        // Tier 3: Pure-Java ZipFile DEX class index fallback only if any Tier-2 slot is missing
        boolean scannedDex = false;
        if (!unresolvedSlots.isEmpty()) {
            List<String> candidates = scanPluginDexClasses(pluginCl, cfg);
            if (!candidates.isEmpty()) {
                scannedDex = true;
                resolveTier3(pluginCl, sym, candidates);
            }
        }

        // Complete dependent secondary members after all classes are finalized
        resolveSecondaryMembers(sym);

        appendTag(summary, "bg", sym.backgroundHelperCls);
        appendTag(summary, "grad", sym.gradDrawableCls);
        appendTag(summary, "frag", sym.animFragmentCls);
        appendTag(summary, "scene", sym.sceneBuilderCls);
        appendTag(summary, "ml", sym.multiLightCls);
        appendTag(summary, "le", sym.lightEffectMgrCls);
        appendTag(summary, "su", sym.sysUiStateHelperCls);
        appendTag(summary, "la", sym.liveAlertRuleMgrCls);
        appendTag(summary, "mm", sym.mediaMultiCardCls);
        appendTag(summary, "mp", sym.mediaPlayerSectionCls);
        appendTag(summary, "mi", sym.mediaMiniSectionCls);
        appendTag(summary, "br", sym.blurRadiusHelperCls);
        if (scannedDex) {
            summary.append(" [dexFallback]");
        }
        sym.resolutionSummary = summary.toString();

        synchronized (CACHE) {
            PluginSymbols existing = CACHE.get(pluginCl);
            if (existing != null) {
                return existing;
            }
            CACHE.put(pluginCl, sym);
        }
        return sym;
    }

    private static void appendTag(StringBuilder sb, String label, Class<?> cls) {
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(label).append('=').append(cls != null ? cls.getSimpleName() : "MISS");
    }

    private static void resolveTier1(ClassLoader cl, PluginSymbols sym) {
        sym.cardBgViewCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.seedling.card.ui.view.CardBackgroundView", cl);
        sym.gradOverlayViewCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.seedling.card.ui.view.CardGradientOverlayView", cl);
        if (sym.gradOverlayViewCls != null) {
            sym.gradDrawableField = findFirstInstanceField(sym.gradOverlayViewCls, Drawable.class);
            if (sym.gradDrawableField != null) {
                sym.gradDrawableCls = sym.gradDrawableField.getType();
                sym.gradDrawableResizeMethod = findDeclaredMethodBySignature(
                        sym.gradDrawableCls, void.class, int.class, int.class);
                sym.gradTripleField = findFieldByTypeName(sym.gradDrawableCls, "kotlin.Triple");
                sym.gradPathField = findFirstInstanceField(sym.gradDrawableCls, Path.class);
                sym.gradRectField = findFirstInstanceField(sym.gradDrawableCls, Rect.class);
            }
        }

        sym.mediaBgViewCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.shared.template.component.media.view.MediaBackGroundView", cl);
        if (sym.mediaBgViewCls != null) {
            sym.mediaBgLightField = findFirstInstanceField(sym.mediaBgViewCls, Drawable.class);
            if (sym.mediaBgLightField != null) {
                sym.multiLightCls = sym.mediaBgLightField.getType();
            }
        }

        sym.pageBgViewCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.shared.template.page.view.PageBackgroundView", cl);
        if (sym.pageBgViewCls != null) {
            sym.pageBgWrapperField = findFirstInstanceField(sym.pageBgViewCls, Drawable.class);
            if (sym.pageBgWrapperField != null && sym.multiLightCls != null) {
                sym.pageWrapperLightField = findFirstInstanceField(
                        sym.pageBgWrapperField.getType(), sym.multiLightCls);
            }
        }

        sym.capsuleContainerCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.seedling.capsule.ui.view.CapsuleContainer", cl);
        if (sym.capsuleContainerCls != null) {
            sym.capsuleListField = findFirstInstanceField(sym.capsuleContainerCls, List.class);
            sym.capsuleUpdateMethod = findCapsuleUpdateMethod(sym.capsuleContainerCls);
        }

        sym.cardContainerCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.seedling.card.ui.view.CardContainer", cl);
        if (sym.cardContainerCls != null) {
            sym.cardListField = findFirstInstanceField(sym.cardContainerCls, List.class);
        }

        sym.instantContainerCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.seedling.card.ui.view.InstantContainer", cl);
        if (sym.instantContainerCls != null) {
            sym.instantUpdateBgMethod = findDeclaredMethodBySignature(
                    sym.instantContainerCls, null,
                    View.class, Rect.class, float.class, int.class, int.class);
            sym.instantViewGetter = findDeclaredNoArgMethod(sym.instantContainerCls, "getInstantView");
            sym.instantViewFallbackField = findDeclaredNamedField(
                    sym.instantContainerCls, View.class, "h", "g");
        }

        sym.cardViewCls = XposedCompat.findClassIfExists(
                "com.oplus.systemui.plugins.seedling.card.ui.view.CardView", cl);
        if (sym.cardViewCls != null) {
            sym.cardViewBindMethod = findCardViewBindMethod(sym.cardViewCls);
            sym.cardViewResetMethod = findCardViewResetMethod(sym.cardViewCls);
        }
    }

    private static List<String> resolveTier2(ClassLoader cl, final PluginSymbols sym) {
        List<String> missing = new ArrayList<>();

        sym.gradDrawableCls = sym.gradDrawableCls != null ? sym.gradDrawableCls
                : resolveCandidate(cl, new String[]{
                        "com.oplus.systemui.plugins.seedling.card.ui.view.f",
                        "com.oplus.systemui.plugins.r8.cp"
                }, new Predicate<Class<?>>() {
                    @Override
                    public boolean test(Class<?> c) {
                        return isGradDrawableClass(c);
                    }
                });
        if (sym.gradDrawableCls != null && sym.gradDrawableResizeMethod == null) {
            sym.gradDrawableResizeMethod = findDeclaredMethodBySignature(
                    sym.gradDrawableCls, void.class, int.class, int.class);
            sym.gradTripleField = findFieldByTypeName(sym.gradDrawableCls, "kotlin.Triple");
            sym.gradPathField = findFirstInstanceField(sym.gradDrawableCls, Path.class);
            sym.gradRectField = findFirstInstanceField(sym.gradDrawableCls, Rect.class);
        }

        sym.multiLightCls = sym.multiLightCls != null ? sym.multiLightCls
                : resolveCandidate(cl, new String[]{
                        "com.oplus.systemui.plugins.shared.template.component.light.f",
                        "com.oplus.systemui.plugins.shared.template.component.light.b"
                }, new Predicate<Class<?>>() {
                    @Override
                    public boolean test(Class<?> c) {
                        return isMultiLightDrawableClass(c);
                    }
                });

        sym.backgroundHelperCls = resolveCandidate(cl, new String[]{
                "com.heytap.log.nx.obus.a",
                "com.oplus.systemui.plugins.r8.t41"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return findBackgroundHelperMethod(c, sym.gradOverlayViewCls) != null;
            }
        });
        if (sym.backgroundHelperCls == null) {
            missing.add("bgHelper");
        }

        sym.animFragmentCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.seedling.card.animation.b",
                "com.oplus.systemui.plugins.r8.ae"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isBlurFragmentClass(c);
            }
        });
        if (sym.animFragmentCls == null) {
            missing.add("animFrag");
        }

        if (sym.animFragmentCls != null) {
            sym.sceneBuilderCls = resolveCandidate(cl, new String[]{
                    "com.heytap.log.collect.auto.d",
                    "com.oplus.systemui.plugins.r8.dw0"
            }, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return findSceneBuilderDelayMethod(c, sym.animFragmentCls) != null;
                }
            });
            if (sym.sceneBuilderCls == null) {
                missing.add("sceneBuilder");
            }
        } else {
            missing.add("sceneBuilder");
        }

        sym.lightEffectMgrCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.seedling.state.g",
                "com.oplus.systemui.plugins.r8.rk0"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isLightEffectManagerClass(c);
            }
        });
        if (sym.lightEffectMgrCls == null) {
            missing.add("lightMgr");
        }

        sym.sysUiStateHelperCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.seedling.state.q",
                "com.oplus.systemui.plugins.r8.hk1"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isSysUiStateHelperClass(c);
            }
        });
        if (sym.sysUiStateHelperCls == null) {
            missing.add("sysUiState");
        }

        sym.liveAlertRuleMgrCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.seedling.notification.rule.d",
                "com.oplus.systemui.plugins.r8.kx0"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return findLiveAlertRuleMethod(c) != null;
            }
        });
        if (sym.liveAlertRuleMgrCls == null) {
            missing.add("laRule");
        }

        sym.mediaMiniSectionCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.shared.template.section.media.M0",
                "com.oplus.systemui.plugins.shared.template.section.media.a2"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isMediaMiniSectionClass(c, sym.multiLightCls, sym.mediaBgViewCls);
            }
        });
        if (sym.mediaMiniSectionCls == null) {
            missing.add("mediaMini");
        }

        sym.mediaPlayerSectionCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.shared.template.section.media.x1",
                "com.oplus.systemui.plugins.shared.template.section.media.g2"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isMediaPlayerSectionClass(c, sym.mediaBgViewCls);
            }
        });
        if (sym.mediaPlayerSectionCls == null) {
            missing.add("mediaPlayer");
        }

        sym.mediaMultiCardCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.shared.template.section.media.j1",
                "com.oplus.systemui.plugins.shared.template.section.media.f2"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isMediaMultiCardSectionClass(c);
            }
        });
        if (sym.mediaMultiCardCls == null) {
            missing.add("mediaMulti");
        }

        sym.blurRadiusHelperCls = resolveCandidate(cl, new String[]{
                "com.oplus.systemui.plugins.seedling.util.d",
                "com.oplus.systemui.plugins.r8.b50"
        }, new Predicate<Class<?>>() {
            @Override
            public boolean test(Class<?> c) {
                return isBlurRadiusHelperClass(c);
            }
        });
        if (sym.blurRadiusHelperCls == null) {
            missing.add("blurRadius");
        }

        return missing;
    }

    private static void resolveTier3(ClassLoader cl, PluginSymbols sym, List<String> candidates) {
        if (sym.gradDrawableCls == null) {
            sym.gradDrawableCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return isGradDrawableClass(c);
                }
            });
            if (sym.gradDrawableCls != null) {
                sym.gradDrawableResizeMethod = findDeclaredMethodBySignature(
                        sym.gradDrawableCls, void.class, int.class, int.class);
                sym.gradTripleField = findFieldByTypeName(sym.gradDrawableCls, "kotlin.Triple");
                sym.gradPathField = findFirstInstanceField(sym.gradDrawableCls, Path.class);
                sym.gradRectField = findFirstInstanceField(sym.gradDrawableCls, Rect.class);
            }
        }
        if (sym.backgroundHelperCls == null) {
            sym.backgroundHelperCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return findBackgroundHelperMethod(c, sym.gradOverlayViewCls) != null;
                }
            });
        }
        if (sym.animFragmentCls == null) {
            sym.animFragmentCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return isBlurFragmentClass(c);
                }
            });
        }
        if (sym.sceneBuilderCls == null && sym.animFragmentCls != null) {
            final Class<?> fragCls = sym.animFragmentCls;
            sym.sceneBuilderCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return findSceneBuilderDelayMethod(c, fragCls) != null;
                }
            });
        }
        if (sym.lightEffectMgrCls == null) {
            sym.lightEffectMgrCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return isLightEffectManagerClass(c);
                }
            });
        }
        if (sym.sysUiStateHelperCls == null) {
            sym.sysUiStateHelperCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return isSysUiStateHelperClass(c);
                }
            });
        }
        if (sym.liveAlertRuleMgrCls == null) {
            sym.liveAlertRuleMgrCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return findLiveAlertRuleMethod(c) != null;
                }
            });
        }
        if (sym.mediaMiniSectionCls == null) {
            sym.mediaMiniSectionCls = scanCandidates(cl, candidates,
                    "com.oplus.systemui.plugins.shared.template.section.media.",
                    new Predicate<Class<?>>() {
                        @Override
                        public boolean test(Class<?> c) {
                            return isMediaMiniSectionClass(c, sym.multiLightCls, sym.mediaBgViewCls);
                        }
                    });
        }
        if (sym.mediaPlayerSectionCls == null) {
            sym.mediaPlayerSectionCls = scanCandidates(cl, candidates,
                    "com.oplus.systemui.plugins.shared.template.section.media.",
                    new Predicate<Class<?>>() {
                        @Override
                        public boolean test(Class<?> c) {
                            return isMediaPlayerSectionClass(c, sym.mediaBgViewCls);
                        }
                    });
        }
        if (sym.mediaMultiCardCls == null) {
            sym.mediaMultiCardCls = scanCandidates(cl, candidates,
                    "com.oplus.systemui.plugins.shared.template.section.media.",
                    new Predicate<Class<?>>() {
                        @Override
                        public boolean test(Class<?> c) {
                            return isMediaMultiCardSectionClass(c);
                        }
                    });
        }
        if (sym.blurRadiusHelperCls == null) {
            sym.blurRadiusHelperCls = scanCandidates(cl, candidates, null, new Predicate<Class<?>>() {
                @Override
                public boolean test(Class<?> c) {
                    return isBlurRadiusHelperClass(c);
                }
            });
        }
    }

    private static void resolveSecondaryMembers(PluginSymbols sym) {
        if (sym.backgroundHelperCls != null) {
            sym.backgroundHelperMethod = findBackgroundHelperMethod(
                    sym.backgroundHelperCls, sym.gradOverlayViewCls);
        }
        if (sym.animFragmentCls != null) {
            sym.animFragmentBuildMethod = findDeclaredOneArgReturnMethod(
                    sym.animFragmentCls, Animator.class);
            sym.animFragmentTargetField = findFirstInstanceFieldExact(
                    sym.animFragmentCls, Object.class);
            sym.animFragmentInterpField = findFirstInstanceField(
                    sym.animFragmentCls, TimeInterpolator.class);
            Field[] fltFields = findInstanceFieldsByType(sym.animFragmentCls, float.class, 2);
            sym.animFragmentStartField = findDeclaredNamedField(
                    sym.animFragmentCls, float.class, "f");
            sym.animFragmentEndField = findDeclaredNamedField(
                    sym.animFragmentCls, float.class, "g");
            if (sym.animFragmentStartField == null && fltFields.length >= 1) {
                sym.animFragmentStartField = fltFields[0];
            }
            if (sym.animFragmentEndField == null && fltFields.length >= 2) {
                sym.animFragmentEndField = fltFields[1];
            }
        }
        if (sym.sceneBuilderCls != null && sym.animFragmentCls != null) {
            sym.sceneBuilderDelayMethod = findSceneBuilderDelayMethod(
                    sym.sceneBuilderCls, sym.animFragmentCls);
        }
        if (sym.lightEffectMgrCls != null) {
            sym.lightEffectUpdateMethod = findSingleNoArgVoidMethod(sym.lightEffectMgrCls);
        }
        if (sym.sysUiStateHelperCls != null) {
            sym.sysUiStateSingletonField = findStaticSelfField(sym.sysUiStateHelperCls);
            sym.sysUiStatePanAodMethod = findSingleNoArgMethodReturning(
                    sym.sysUiStateHelperCls, boolean.class);
        }
        if (sym.liveAlertRuleMgrCls != null) {
            sym.liveAlertRuleMethod = findLiveAlertRuleMethod(sym.liveAlertRuleMgrCls);
        }

        Class<?> jobTokenCls = null;
        if (sym.mediaMiniSectionCls != null) {
            sym.mediaMiniContainerField = findDeclaredNamedField(
                    sym.mediaMiniSectionCls, ViewGroup.class, "c");
            if (sym.mediaMiniContainerField == null) {
                sym.mediaMiniContainerField = findFirstInstanceField(
                        sym.mediaMiniSectionCls, ViewGroup.class);
            }
            if (sym.multiLightCls != null) {
                sym.mediaMiniLightField = findFirstInstanceField(
                        sym.mediaMiniSectionCls, sym.multiLightCls);
            }
            sym.mediaMiniVmField = findSectionVmField(sym.mediaMiniSectionCls, "b");
            sym.mediaMiniApplyMethod = findDeclaredNoArgVoidMethod(
                    sym.mediaMiniSectionCls, "m");
            if (sym.mediaMiniApplyMethod == null) {
                sym.mediaMiniApplyMethod = findMediaMiniApplyMethod(sym.mediaMiniSectionCls);
            }
            sym.mediaMiniBindMethod = findSectionBindMethod(sym.mediaMiniSectionCls, null);
            if (sym.mediaMiniBindMethod != null) {
                jobTokenCls = sym.mediaMiniBindMethod.getReturnType();
            }
        }

        if (sym.mediaPlayerSectionCls != null) {
            if (sym.mediaBgViewCls != null) {
                sym.mediaPlayerBgField = findFirstInstanceField(
                        sym.mediaPlayerSectionCls, sym.mediaBgViewCls);
            }
            sym.mediaPlayerVmField = findSectionVmField(sym.mediaPlayerSectionCls, "l");
            sym.mediaPlayerSyncStaticMethod = findDeclaredStaticOneArgVoidMethod(
                    sym.mediaPlayerSectionCls, sym.mediaPlayerSectionCls);
            sym.mediaPlayerSeekColorMethod = findDeclaredNoArgMethod(
                    sym.mediaPlayerSectionCls, "O");
            sym.mediaPlayerSyncInstanceMethod = findDeclaredNoArgMethod(
                    sym.mediaPlayerSectionCls, "Q");
            sym.mediaPlayerBindMethod = findSectionBindMethod(sym.mediaPlayerSectionCls, jobTokenCls);
            if (jobTokenCls == null && sym.mediaPlayerBindMethod != null) {
                jobTokenCls = sym.mediaPlayerBindMethod.getReturnType();
            }
        }

        if (sym.mediaMultiCardCls != null) {
            sym.mediaMultiVpField = findFieldByTypeName(
                    sym.mediaMultiCardCls, "androidx.viewpager2.widget.ViewPager2");
            sym.mediaMultiAdapterField = findFieldByTypeNamePrefix(
                    sym.mediaMultiCardCls, "ListAdapter", "RecyclerView$Adapter");
            if (sym.mediaMultiAdapterField == null) {
                sym.mediaMultiAdapterField = findListAdapterField(sym.mediaMultiCardCls);
            }
            if (sym.mediaMultiAdapterField != null) {
                sym.mediaMultiAdapterCls = sym.mediaMultiAdapterField.getType();
                sym.mediaMultiAdapterGetItemMethod = findAdapterGetItemMethod(sym.mediaMultiAdapterCls);
                sym.mediaMultiAdapterSubmitMethod = findAdapterSubmitMethod(sym.mediaMultiAdapterCls);
                if (sym.mediaMultiAdapterGetItemMethod != null && sym.mediaPlayerSectionCls != null) {
                    sym.mediaMultiVhSectionField = findFirstInstanceField(
                            sym.mediaMultiAdapterGetItemMethod.getReturnType(),
                            sym.mediaPlayerSectionCls);
                }
            }
            sym.mediaMultiSyncMethod = findDeclaredNoArgMethod(sym.mediaMultiCardCls, "w");
            if (sym.mediaMultiSyncMethod == null) {
                sym.mediaMultiSyncMethod = findDeclaredNoArgMethod(sym.mediaMultiCardCls, "x");
            }
            sym.mediaMultiBindMethod = findSectionBindMethod(sym.mediaMultiCardCls, jobTokenCls);
        }
    }

    private static Class<?> resolveCandidate(ClassLoader cl, String[] candidates,
                                             Predicate<Class<?>> validator) {
        for (String name : candidates) {
            Class<?> cls = XposedCompat.findClassIfExists(name, cl);
            if (cls != null && (validator == null || validator.test(cls))) {
                return cls;
            }
        }
        return null;
    }

    private static Class<?> scanCandidates(ClassLoader cl, List<String> names,
                                           String requiredPrefix, Predicate<Class<?>> validator) {
        for (int i = 0, n = names.size(); i < n; i++) {
            String name = names.get(i);
            if (requiredPrefix != null && !name.startsWith(requiredPrefix)) {
                continue;
            }
            try {
                Class<?> cls = XposedCompat.findClassIfExists(name, cl);
                if (cls != null && validator.test(cls)) {
                    return cls;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    // ---- Structural Predicates ----

    static boolean isGradDrawableClass(Class<?> c) {
        if (!Drawable.class.isAssignableFrom(c) || c.getSuperclass() != Drawable.class) {
            return false;
        }
        boolean hasShader = false;
        int intCount = 0;
        boolean hasTriple = false;
        boolean hasPath = false;
        boolean hasRect = false;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> ft = f.getType();
            if ("android.graphics.LinearGradient".equals(ft.getName())
                    || "android.graphics.Shader".equals(ft.getName())) {
                hasShader = true;
            } else if (ft == int.class) {
                intCount++;
            } else if ("kotlin.Triple".equals(ft.getName())) {
                hasTriple = true;
            } else if (ft == Path.class) {
                hasPath = true;
            } else if (ft == Rect.class) {
                hasRect = true;
            }
        }
        return hasShader && intCount >= 5 && hasTriple && hasPath && hasRect
                && findDeclaredMethodBySignature(c, void.class, int.class, int.class) != null;
    }

    static boolean isMultiLightDrawableClass(Class<?> c) {
        if (!Drawable.class.isAssignableFrom(c) || c.getSuperclass() != Drawable.class) {
            return false;
        }
        boolean hasString = false;
        boolean hasValueAnim = false;
        boolean hasPaint = false;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> ft = f.getType();
            if (ft == String.class) {
                hasString = true;
            } else if ("android.animation.ValueAnimator".equals(ft.getName())) {
                hasValueAnim = true;
            } else if ("android.graphics.Paint".equals(ft.getName())) {
                hasPaint = true;
            }
        }
        return hasString && hasValueAnim && hasPaint;
    }

    static Method findBackgroundHelperMethod(Class<?> c, Class<?> gradOverlayViewCls) {
        if (gradOverlayViewCls == null) {
            return null;
        }
        for (Method m : c.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 3
                    && pts[0] == View.class
                    && pts[1].getName().endsWith(".ViewRootManager")
                    && pts[2] == gradOverlayViewCls) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    static boolean isBlurFragmentClass(Class<?> c) {
        boolean hasDrawableCtor = false;
        boolean hasViewCtor = false;
        for (Constructor<?> ctor : c.getDeclaredConstructors()) {
            Class<?>[] pts = ctor.getParameterTypes();
            if (pts.length == 4 && pts[1] == float.class && pts[2] == float.class && pts[3] == long.class) {
                if (pts[0] == Drawable.class) {
                    hasDrawableCtor = true;
                } else if (pts[0] == View.class) {
                    hasViewCtor = true;
                }
            }
        }
        return hasDrawableCtor && hasViewCtor
                && findDeclaredOneArgReturnMethod(c, Animator.class) != null;
    }

    static Method findSceneBuilderDelayMethod(Class<?> c, Class<?> animFragCls) {
        if (animFragCls == null || c == animFragCls) {
            return null;
        }
        Method delayMethod = null;
        boolean hasFluentAddMethod = false;
        for (Method m : c.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 2
                    && pts[1] == long.class
                    && pts[0] != Object.class
                    && pts[0].isAssignableFrom(animFragCls)
                    && m.getReturnType() == void.class) {
                m.setAccessible(true);
                delayMethod = m;
            } else if (pts.length == 1
                    && pts[0] != Object.class
                    && pts[0].isAssignableFrom(animFragCls)
                    && m.getReturnType() == c) {
                hasFluentAddMethod = true;
            }
        }
        return (delayMethod != null && hasFluentAddMethod) ? delayMethod : null;
    }

    static boolean isLightEffectManagerClass(Class<?> c) {
        if (c.isInterface() || Modifier.isAbstract(c.getModifiers())) {
            return false;
        }
        if (c.getSuperclass() == null || c.getSuperclass() == Object.class) {
            return false;
        }
        if (findStaticSelfField(c) == null) {
            return false;
        }
        int nonStaticFields = 0;
        boolean hasIntField = false;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            nonStaticFields++;
            if (f.getType() == int.class) {
                hasIntField = true;
            }
            if (View.class.isAssignableFrom(f.getType())) {
                return false;
            }
        }
        if (!hasIntField || nonStaticFields > 5) {
            return false;
        }
        return findSingleNoArgVoidMethod(c) != null && c.getDeclaredMethods().length <= 3;
    }

    static boolean isSysUiStateHelperClass(Class<?> c) {
        if (c.isInterface() || findStaticSelfField(c) == null) {
            return false;
        }
        boolean hasController = false;
        for (Field f : c.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())
                    && "com.android.systemui.plugins.statusbar.SysUiStateController".equals(
                            f.getType().getName())) {
                hasController = true;
                break;
            }
        }
        return hasController && findSingleNoArgMethodReturning(c, boolean.class) != null;
    }

    static Method findLiveAlertRuleMethod(Class<?> c) {
        for (Method m : c.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != boolean.class) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 2
                    && StatusBarNotification.class.isAssignableFrom(pts[0])
                    && pts[1].getName().endsWith(".NotificationLAStyle")) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    static boolean isMediaMultiCardSectionClass(Class<?> c) {
        boolean hasVp2 = false;
        boolean hasAdapter = false;
        boolean hasDispose = false;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> ft = f.getType();
            if ("androidx.viewpager2.widget.ViewPager2".equals(ft.getName())) {
                hasVp2 = true;
            } else if (isListAdapterType(ft)) {
                hasAdapter = true;
            }
        }
        for (Method m : c.getDeclaredMethods()) {
            if ("dispose".equals(m.getName()) && m.getParameterTypes().length == 0) {
                hasDispose = true;
                break;
            }
        }
        return hasVp2 && hasAdapter && hasDispose;
    }

    static boolean isMediaPlayerSectionClass(Class<?> c, Class<?> mediaBgViewCls) {
        if (mediaBgViewCls == null) {
            return false;
        }
        boolean hasBgView = false;
        boolean hasSeekBar = false;
        boolean hasDispose = false;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> ft = f.getType();
            if (ft == mediaBgViewCls) {
                hasBgView = true;
            } else if ("DirectionAwareSeekBar".equals(ft.getSimpleName())) {
                hasSeekBar = true;
            }
        }
        for (Method m : c.getDeclaredMethods()) {
            if ("dispose".equals(m.getName()) && m.getParameterTypes().length == 0) {
                hasDispose = true;
                break;
            }
        }
        return hasBgView && hasSeekBar && hasDispose;
    }

    static boolean isMediaMiniSectionClass(Class<?> c, Class<?> multiLightCls, Class<?> mediaBgViewCls) {
        if (multiLightCls == null) {
            return false;
        }
        boolean hasStyle = false;
        boolean hasLight = false;
        boolean hasViewGroup = false;
        boolean hasDispose = false;
        for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> ft = f.getType();
            if (ft == mediaBgViewCls) {
                return false;
            }
            if (ft == multiLightCls) {
                hasLight = true;
            } else if (ft == ViewGroup.class) {
                hasViewGroup = true;
            } else if ("com.oplus.systemui.plugins.shared.data.model.LACardSectionStyle".equals(ft.getName())) {
                hasStyle = true;
            }
        }
        for (Method m : c.getDeclaredMethods()) {
            if ("dispose".equals(m.getName()) && m.getParameterTypes().length == 0) {
                hasDispose = true;
                break;
            }
        }
        return hasStyle && hasLight && hasViewGroup && hasDispose;
    }

    static boolean isBlurRadiusHelperClass(Class<?> c) {
        if (c.getName().contains("$")
                || c.getSuperclass() != Object.class
                || !Modifier.isAbstract(c.getModifiers())) {
            return false;
        }
        if (c.getDeclaredConstructors().length != 0 || c.getDeclaredMethods().length != 0) {
            return false;
        }
        Field[] fields = c.getDeclaredFields();
        if (fields.length != 3) {
            return false;
        }
        Class<?> lazyType = null;
        boolean hasA = false;
        boolean hasB = false;
        boolean hasC = false;
        for (Field f : fields) {
            if (!Modifier.isStatic(f.getModifiers()) || !Modifier.isFinal(f.getModifiers())) {
                return false;
            }
            String fn = f.getName();
            if ("a".equals(fn)) {
                hasA = true;
            } else if ("b".equals(fn)) {
                hasB = true;
            } else if ("c".equals(fn)) {
                hasC = true;
            } else {
                return false;
            }
            if (lazyType == null) {
                lazyType = f.getType();
            } else if (f.getType() != lazyType) {
                return false;
            }
        }
        return hasA && hasB && hasC && findDeclaredNoArgMethod(lazyType, "getValue") != null;
    }

    // ---- Member Lookup Helpers ----

    private static Field findFirstInstanceField(Class<?> cls, Class<?> assignableType) {
        if (cls == null || assignableType == null) {
            return null;
        }
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())
                    && assignableType.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findFirstInstanceFieldExact(Class<?> cls, Class<?> exactType) {
        if (cls == null || exactType == null) {
            return null;
        }
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == exactType) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field[] findInstanceFieldsByType(Class<?> cls, Class<?> exactType, int max) {
        List<Field> list = new ArrayList<>();
        if (cls != null && exactType != null) {
            for (Field f : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && f.getType() == exactType) {
                    f.setAccessible(true);
                    list.add(f);
                    if (list.size() >= max) {
                        break;
                    }
                }
            }
        }
        return list.toArray(new Field[0]);
    }

    private static Field findFieldByTypeName(Class<?> cls, String typeName) {
        if (cls == null || typeName == null) {
            return null;
        }
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && typeName.equals(f.getType().getName())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findFieldByTypeNamePrefix(Class<?> cls, String simpleA, String simpleB) {
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            Class<?> s = f.getType();
            while (s != null && s != Object.class) {
                String n = s.getSimpleName();
                if (simpleA.equals(n) || simpleB.equals(n)) {
                    f.setAccessible(true);
                    return f;
                }
                s = s.getSuperclass();
            }
        }
        return null;
    }

    private static boolean isListAdapterType(Class<?> ft) {
        Class<?> s = ft;
        while (s != null && s != Object.class) {
            if ("androidx.recyclerview.widget.ListAdapter".equals(s.getName())) {
                return true;
            }
            s = s.getSuperclass();
        }
        return false;
    }

    private static Field findListAdapterField(Class<?> cls) {
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && isListAdapterType(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Field findDeclaredNamedField(Class<?> cls, Class<?> expectedType, String... names) {
        if (cls == null || names == null) {
            return null;
        }
        for (String name : names) {
            try {
                Field f = cls.getDeclaredField(name);
                if (!Modifier.isStatic(f.getModifiers())
                        && (expectedType == null || expectedType.isAssignableFrom(f.getType()))) {
                    f.setAccessible(true);
                    return f;
                }
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Field findStaticSelfField(Class<?> cls) {
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && f.getType() == cls) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private static Method findDeclaredMethodBySignature(Class<?> cls, Class<?> returnType,
                                                        Class<?>... params) {
        if (cls == null) {
            return null;
        }
        for (Method m : cls.getDeclaredMethods()) {
            if (returnType != null && m.getReturnType() != returnType) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length != params.length) {
                continue;
            }
            boolean match = true;
            for (int i = 0; i < pts.length; i++) {
                if (pts[i] != params[i]) {
                    match = false;
                    break;
                }
            }
            if (match) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findDeclaredNoArgMethod(Class<?> cls, String name) {
        if (cls == null || name == null) {
            return null;
        }
        try {
            Method m = cls.getDeclaredMethod(name);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findDeclaredNoArgVoidMethod(Class<?> cls, String name) {
        Method m = findDeclaredNoArgMethod(cls, name);
        return (m != null && !Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class)
                ? m : null;
    }

    private static Method findDeclaredStaticOneArgVoidMethod(Class<?> cls, Class<?> paramType) {
        for (Method m : cls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class) {
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length == 1 && pts[0] == paramType) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static Method findDeclaredOneArgReturnMethod(Class<?> cls, Class<?> returnType) {
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 1
                    && returnType.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findSingleNoArgVoidMethod(Class<?> cls) {
        Method found = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 0
                    && m.getReturnType() == void.class) {
                if (found != null) {
                    return null;
                }
                m.setAccessible(true);
                found = m;
            }
        }
        return found;
    }

    private static Method findSingleNoArgMethodReturning(Class<?> cls, Class<?> returnType) {
        Method found = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 0
                    && m.getReturnType() == returnType) {
                if (found != null) {
                    return null;
                }
                m.setAccessible(true);
                found = m;
            }
        }
        return found;
    }

    private static Method findCapsuleUpdateMethod(Class<?> capCls) {
        Method direct = null;
        for (Method m : capCls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 2 && pts[1] == boolean.class
                    && !pts[0].isPrimitive() && pts[0] != View.class) {
                m.setAccessible(true);
                if ("h".equals(m.getName())) {
                    return m;
                }
                if (direct == null) {
                    direct = m;
                }
            }
        }
        return direct;
    }

    private static Method findCardViewBindMethod(Class<?> cardViewCls) {
        Method getAnimState = findDeclaredNoArgMethod(cardViewCls, "getAnimatorState");
        Class<?> animStateCls = getAnimState != null ? getAnimState.getReturnType() : null;
        for (Method m : cardViewCls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || m.getReturnType() != void.class) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length != 1) {
                continue;
            }
            Class<?> pt = pts[0];
            if (pt.isPrimitive() || pt == String.class || pt == PrintWriter.class
                    || pt == Rect.class || pt == MotionEvent.class || pt == animStateCls) {
                continue;
            }
            if (pt.getName().startsWith("com.oplus.systemui.plugins.")) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findCardViewResetMethod(Class<?> cardViewCls) {
        Method mJ = findDeclaredNoArgVoidMethod(cardViewCls, "j");
        if (mJ != null) {
            return mJ;
        }
        return findDeclaredNoArgVoidMethod(cardViewCls, "h");
    }

    private static Field findSectionVmField(Class<?> secCls, String preferredName) {
        Field pref = findDeclaredNamedField(secCls, null, preferredName);
        if (pref != null && hasNoArgMethod(pref.getType(), "release")) {
            return pref;
        }
        for (Field f : secCls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && hasNoArgMethod(f.getType(), "release")) {
                f.setAccessible(true);
                return f;
            }
        }
        return pref;
    }

    private static boolean hasNoArgMethod(Class<?> cls, String name) {
        if (cls == null || cls.isPrimitive()) {
            return false;
        }
        return findDeclaredNoArgMethod(cls, name) != null;
    }

    private static Method findMediaMiniApplyMethod(Class<?> miniCls) {
        for (Method m : miniCls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())
                    && m.getParameterTypes().length == 0
                    && m.getReturnType() == void.class
                    && !"dispose".equals(m.getName())
                    && "m".equals(m.getName())) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findSectionBindMethod(Class<?> secCls, Class<?> knownTokenType) {
        if (knownTokenType != null) {
            for (Method m : secCls.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers())
                        && m.getParameterTypes().length == 0
                        && m.getReturnType() == knownTokenType) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        Method mB = findDeclaredNoArgMethod(secCls, "b");
        if (isValidJobTokenReturn(mB)) {
            return mB;
        }
        Method mC = findDeclaredNoArgMethod(secCls, "c");
        if (isValidJobTokenReturn(mC)) {
            return mC;
        }
        for (Method m : secCls.getDeclaredMethods()) {
            if (isValidJobTokenReturn(m)) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static boolean isValidJobTokenReturn(Method m) {
        if (m == null || Modifier.isStatic(m.getModifiers()) || m.getParameterTypes().length != 0) {
            return false;
        }
        Class<?> rt = m.getReturnType();
        if (rt == void.class || rt.isPrimitive() || rt == Object.class
                || rt == ViewGroup.class || rt == Map.class) {
            return false;
        }
        return rt.getName().startsWith("com.oplus.systemui.plugins.")
                && !hasNoArgMethod(rt, "release");
    }

    private static Method findAdapterGetItemMethod(Class<?> adapterCls) {
        for (Method m : adapterCls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            Class<?> rt = m.getReturnType();
            if (pts.length == 1 && pts[0] == int.class
                    && !rt.isPrimitive() && rt != void.class) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    private static Method findAdapterSubmitMethod(Class<?> adapterCls) {
        for (Method m : adapterCls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] pts = m.getParameterTypes();
            if (pts.length == 2 && List.class.isAssignableFrom(pts[0])) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    // ---- Tier-3 Pure-Java DEX Class Indexer ----

    static List<String> scanPluginDexClasses(ClassLoader pluginCl, ConfigStore.HookConfig cfg) {
        String apkPath = extractPluginApkPath(pluginCl);
        if (apkPath == null) {
            return Collections.emptyList();
        }
        try {
            return readPluginClassNamesFromApk(apkPath);
        } catch (Throwable t) {
            if (cfg != null) {
                cfg.note("PluginCompatResolver DEX scan failed: " + t);
            }
            return Collections.emptyList();
        }
    }

    private static String extractPluginApkPath(ClassLoader pluginCl) {
        Pattern p = Pattern.compile("(?:zip file \")([^\"]+\\.apk)\"|([^\\s\",\\[\\];:]+\\.apk)");
        ClassLoader cur = pluginCl;
        for (int i = 0; i < 4 && cur != null; i++) {
            String desc = cur.toString();
            Matcher m = p.matcher(desc);
            while (m.find()) {
                String path = m.group(1) != null ? m.group(1) : m.group(2);
                if (path != null && new File(path).isFile()) {
                    return path;
                }
            }
            cur = cur.getParent();
        }
        File sysDefault = new File("/system_ext/app/SystemUIPlugin/SystemUIPlugin.apk");
        return sysDefault.isFile() ? sysDefault.getAbsolutePath() : null;
    }

    static List<String> readPluginClassNamesFromApk(String apkPath) throws IOException {
        List<String> out = new ArrayList<>(512);
        try (ZipFile zf = new ZipFile(apkPath)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry entry = en.nextElement();
                String name = entry.getName();
                if (name.startsWith("classes") && name.endsWith(".dex") && !name.contains("/")) {
                    byte[] dex = readEntryBytes(zf, entry);
                    parseDexClassNames(dex, out);
                }
            }
        }
        return out;
    }

    private static byte[] readEntryBytes(ZipFile zf, ZipEntry entry) throws IOException {
        int initCap = entry.getSize() > 0 && entry.getSize() < (64 * 1024 * 1024)
                ? (int) entry.getSize() : 65536;
        ByteArrayOutputStream baos = new ByteArrayOutputStream(initCap);
        byte[] buf = new byte[16384];
        try (InputStream is = zf.getInputStream(entry)) {
            int n;
            while ((n = is.read(buf)) >= 0) {
                if (n > 0) {
                    baos.write(buf, 0, n);
                }
            }
        }
        return baos.toByteArray();
    }

    private static void parseDexClassNames(byte[] dex, List<String> out) {
        if (dex == null || dex.length < 112) {
            return;
        }
        // Check "dex\n" magic
        if (dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x' || dex[3] != '\n') {
            return;
        }
        int stringIdsSize = readLeInt(dex, 56);
        int stringIdsOff = readLeInt(dex, 60);
        int typeIdsSize = readLeInt(dex, 64);
        int typeIdsOff = readLeInt(dex, 68);
        int classDefsSize = readLeInt(dex, 96);
        int classDefsOff = readLeInt(dex, 100);
        if (stringIdsOff < 0 || typeIdsOff < 0 || classDefsOff < 0
                || classDefsOff + (long) classDefsSize * 32 > dex.length) {
            return;
        }
        for (int i = 0; i < classDefsSize; i++) {
            int typeIdx = readLeInt(dex, classDefsOff + i * 32);
            if (typeIdx < 0 || typeIdx >= typeIdsSize) {
                continue;
            }
            int strIdx = readLeInt(dex, typeIdsOff + typeIdx * 4);
            if (strIdx < 0 || strIdx >= stringIdsSize) {
                continue;
            }
            int strDataOff = readLeInt(dex, stringIdsOff + strIdx * 4);
            String desc = readDexMutf8String(dex, strDataOff);
            if (desc == null || !desc.startsWith("L") || !desc.endsWith(";")) {
                continue;
            }
            String className = desc.substring(1, desc.length() - 1).replace('/', '.');
            if (matchesWatchPrefix(className)) {
                out.add(className);
            }
        }
    }

    private static boolean matchesWatchPrefix(String className) {
        for (String p : PKG_SCAN_PREFIXES) {
            if (className.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    private static int readLeInt(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    private static String readDexMutf8String(byte[] dex, int off) {
        if (off < 0 || off >= dex.length) {
            return null;
        }
        int pos = off;
        // Skip ULEB128 utf16_size
        while (pos < dex.length && (dex[pos] & 0x80) != 0) {
            pos++;
        }
        pos++;
        int start = pos;
        while (pos < dex.length && dex[pos] != 0) {
            pos++;
        }
        if (pos <= start || pos > dex.length) {
            return null;
        }
        return new String(dex, start, pos - start, StandardCharsets.UTF_8);
    }
}
