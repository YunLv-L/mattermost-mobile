// Copyright (c) 2015-present Mattermost, Inc. All Rights Reserved.
// See LICENSE.txt for license information.

import {NativeModules, Platform} from 'react-native';

import {Device} from '@constants';
import {logWarning} from '@utils/log';

/**
 * UnifiedPush (ntfy) transport.
 *
 * Devices without Google Play Services cannot receive FCM messages, so the push endpoint
 * has to come from a UnifiedPush distributor instead. The native side (NtfyPushModule)
 * talks to the distributor; this module only exposes what the app needs.
 */

type NtfyPushNativeModule = {
    isGooglePlayServicesAvailable: () => Promise<boolean>;
    getDistributors: () => Promise<string[]>;
    register: (instance: string) => Promise<string>;
    registerEmbedded: (instance: string) => Promise<string>;
    unregister: (instance: string) => Promise<boolean>;
    getEndpoint: (instance: string) => Promise<string | null>;
    getLastMessage: () => Promise<string | null>;
    getRegistrationError: () => Promise<string | null>;
    startForegroundService: () => void;
    stopForegroundService: () => void;
};

// One registration per install is enough: the endpoint is device level, and every
// connected server receives the same device token.
export const UNIFIED_PUSH_INSTANCE = 'mattermost';

export const UNIFIED_PUSH_PREFIX = Device.PUSH_NOTIFY_ANDROID_UNIFIED_PUSH;

const nativeModule = NativeModules.NtfyPush as NtfyPushNativeModule | undefined;

export const isUnifiedPushAvailable = () => Platform.OS === 'android' && Boolean(nativeModule);

/**
 * `false` when Google Play Services is missing, disabled or outdated. Any failure is
 * treated as available so an unexpected native error never strands the app on a
 * transport it cannot use.
 */
export const hasGooglePlayServices = async (): Promise<boolean> => {
    if (!nativeModule) {
        return true;
    }

    try {
        return await nativeModule.isGooglePlayServicesAvailable();
    } catch {
        return true;
    }
};

/** True when FCM cannot work and push has to go through UnifiedPush instead. */
export const shouldUseUnifiedPush = async (): Promise<boolean> => {
    if (!isUnifiedPushAvailable()) {
        return false;
    }

    const gmsAvailable = await hasGooglePlayServices();
    return !gmsAvailable;
};

export const getUnifiedPushDistributors = async (): Promise<string[]> => {
    if (!nativeModule) {
        return [];
    }

    try {
        return await nativeModule.getDistributors();
    } catch {
        return [];
    }
};

/**
 * Resolves with the endpoint for this device, or undefined when none is available.
 *
 * The embedded distributor is tried first: it generates the topic locally, so it always
 * answers immediately and needs nothing installed. Only when it fails do we fall back to an
 * external distributor, which is the path that can be missing, denied or time out.
 */
export const requestUnifiedPushEndpoint = async (): Promise<string | undefined> => {
    if (!nativeModule) {
        return undefined;
    }

    if (typeof nativeModule.registerEmbedded === 'function') {
        try {
            const embedded = await nativeModule.registerEmbedded(UNIFIED_PUSH_INSTANCE);
            if (embedded) {
                return embedded;
            }
        } catch (error) {
            logWarning('UnifiedPush: embedded transport failed, falling back to a distributor', error);
        }
    }

    try {
        const endpoint = await nativeModule.register(UNIFIED_PUSH_INSTANCE);
        return endpoint || undefined;
    } catch (error) {
        logWarning('UnifiedPush: registration failed', error);
        return undefined;
    }
};

export const getStoredUnifiedPushEndpoint = async (): Promise<string | undefined> => {
    if (!nativeModule) {
        return undefined;
    }

    try {
        const endpoint = await nativeModule.getEndpoint(UNIFIED_PUSH_INSTANCE);
        return endpoint || undefined;
    } catch {
        return undefined;
    }
};

export const getLastUnifiedPushMessage = async (): Promise<string | undefined> => {
    if (!nativeModule) {
        return undefined;
    }

    try {
        const message = await nativeModule.getLastMessage();
        return message || undefined;
    } catch {
        return undefined;
    }
};

/**
 * Keeps the process alive so the distributor can deliver messages. Without FCM there is no
 * wake-up path, so an app reclaimed by the OS simply misses its pushes. Starting a
 * foreground service from the background is forbidden on Android 12+, which is why this is
 * called while the app is in the foreground; the native side swallows a refusal.
 */
export const startUnifiedPushService = () => {
    if (!nativeModule) {
        return;
    }

    try {
        nativeModule.startForegroundService();
    } catch (error) {
        logWarning('UnifiedPush: could not start the keep-alive service', error);
    }
};

export const stopUnifiedPushService = () => {
    if (!nativeModule) {
        return;
    }

    try {
        nativeModule.stopForegroundService();
    } catch (error) {
        logWarning('UnifiedPush: could not stop the keep-alive service', error);
    }
};

export const unregisterUnifiedPush = async (): Promise<boolean> => {
    if (!nativeModule) {
        return false;
    }

    try {
        return await nativeModule.unregister(UNIFIED_PUSH_INSTANCE);
    } catch (error) {
        logWarning('UnifiedPush: unregister failed', error);
        return false;
    }
};

/**
 * Builds the device token sent to the server: `android_rn:<endpoint>`.
 *
 * The prefix is not ours to choose. Mattermost 12 validates device ids against its own
 * list of client prefixes and rejects anything else twice: `400 invalid_body_param`
 * on PUT /users/sessions/device, and a plain `401 invalid credentials` at login, which
 * is indistinguishable from a wrong password. A self-made `android_up-v1:` prefix hit
 * both, so the endpoint now travels under the Android React Native prefix.
 *
 * Telling the transports apart is the gateway's job, and it does not need the prefix:
 * an FCM token never contains a URL scheme.
 */
export const buildUnifiedPushDeviceToken = (endpoint: string) => `${Device.PUSH_NOTIFY_ANDROID_REACT_NATIVE}:${endpoint}`;