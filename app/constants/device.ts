// Copyright (c) 2015-present Mattermost, Inc. All Rights Reserved.
// See LICENSE.txt for license information.

import {isTablet} from '@utils/helpers';

export default {
    IS_TABLET: isTablet(),
    PUSH_NOTIFY_ANDROID_REACT_NATIVE: 'android_rn',
    PUSH_NOTIFY_APPLE_REACT_NATIVE: 'apple_rn',

    // Devices without Google Play Services report a UnifiedPush endpoint instead of an
    // FCM token. The distinct prefix keeps the server from handing an https:// endpoint
    // to FCM, which only understands registration tokens.
    PUSH_NOTIFY_ANDROID_UNIFIED_PUSH: 'android_up',
};
