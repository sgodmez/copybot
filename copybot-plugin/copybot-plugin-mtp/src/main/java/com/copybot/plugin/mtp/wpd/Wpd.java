package com.copybot.plugin.mtp.wpd;

/**
 * The identifiers of the Windows Portable Devices API (SDK 10.0.26100: PortableDeviceApi.h, PortableDeviceTypes.h,
 * PortableDevice.h) and the indexes of the methods called in their interfaces' tables.
 */
final class Wpd {

    private Wpd() {
    }

    // classes
    static final String CLSID_DEVICE_MANAGER = "0af10cec-2ecd-4b92-9581-34f6ae0637f3";
    static final String CLSID_DEVICE_FTM = "f7c0039a-4762-488a-b4b3-760ef9a1ba9b";
    static final String CLSID_VALUES = "0c15d503-d017-47ce-9016-7b3f978721cc";
    static final String CLSID_KEY_COLLECTION = "de2d022d-2480-43be-97f0-d1fa2cf98f4f";
    static final String CLSID_PROP_VARIANT_COLLECTION = "08a99e2f-6d6d-4b80-af5a-baf2bcbe4cb9";

    // interfaces
    static final String IID_DEVICE_MANAGER = "a1567595-4c2f-4574-a6fa-ecef917b9a40";
    static final String IID_DEVICE = "625e2df8-6392-4cf0-9ad1-3cfa5f17775c";
    static final String IID_VALUES = "6848f6f2-3155-4f86-b6f5-263eeeab3143";
    static final String IID_KEY_COLLECTION = "dada2357-e0ad-492e-98db-dd61c53ba353";
    static final String IID_PROP_VARIANT_COLLECTION = "89b2e422-4f1b-4316-bcef-a44afea83eb3";

    // IPortableDeviceManager
    static final int MANAGER_GET_DEVICES = 3;
    static final int MANAGER_GET_FRIENDLY_NAME = 5;
    static final int MANAGER_GET_DESCRIPTION = 6;
    static final int MANAGER_GET_MANUFACTURER = 7;
    // IPortableDevice
    static final int DEVICE_OPEN = 3;
    static final int DEVICE_CONTENT = 5;
    static final int DEVICE_CLOSE = 8;
    // IPortableDeviceContent
    static final int CONTENT_ENUM_OBJECTS = 3;
    static final int CONTENT_PROPERTIES = 4;
    static final int CONTENT_TRANSFER = 5;
    static final int CONTENT_CREATE_WITH_DATA = 7;
    static final int CONTENT_DELETE = 8;
    static final int CONTENT_IDS_FROM_PERSISTENT_IDS = 9;
    // IEnumPortableDeviceObjectIDs
    static final int ENUM_NEXT = 3;
    // IPortableDeviceProperties
    static final int PROPERTIES_GET_VALUES = 5;
    // IPortableDeviceResources
    static final int RESOURCES_GET_STREAM = 5;
    // IPortableDeviceValues
    static final int VALUES_GET_VALUE = 6;
    static final int VALUES_SET_STRING = 7;
    static final int VALUES_GET_STRING = 8;
    static final int VALUES_SET_UNSIGNED_LARGE = 13;
    static final int VALUES_GET_UNSIGNED_LARGE = 14;
    static final int VALUES_GET_BOOL = 24;
    static final int VALUES_SET_GUID = 27;
    static final int VALUES_GET_GUID = 28;
    // IPortableDeviceKeyCollection, IPortableDevicePropVariantCollection
    static final int COLLECTION_GET_COUNT = 3;
    static final int COLLECTION_GET_AT = 4;
    static final int COLLECTION_ADD = 5;
    // IStream
    static final int STREAM_READ = 3;
    static final int STREAM_WRITE = 4;
    static final int STREAM_COMMIT = 8;

    /** The object of the device itself, parent of its storages. */
    static final String DEVICE_OBJECT_ID = "DEVICE";

    // property sets
    static final String OBJECT_PROPERTIES = "EF6B490D-5CD8-437A-AFFC-DA8B60EE4A3C";
    static final String DEVICE_PROPERTIES = "26D4979A-E643-4626-9E2B-736DC0C92FDC";
    static final String RESOURCE_PROPERTIES = "E81E79BE-34F0-41BF-B53F-F1A06AE87842";

    // WPD_OBJECT_* ids
    static final int OBJECT_PARENT_ID = 3;
    static final int OBJECT_NAME = 4;
    static final int OBJECT_PERSISTENT_UNIQUE_ID = 5;
    static final int OBJECT_FORMAT = 6;
    static final int OBJECT_CONTENT_TYPE = 7;
    static final int OBJECT_ISHIDDEN = 9;
    static final int OBJECT_SIZE = 11;
    static final int OBJECT_ORIGINAL_FILE_NAME = 12;
    static final int OBJECT_DATE_CREATED = 18;
    static final int OBJECT_DATE_MODIFIED = 19;
    // WPD_DEVICE_* ids
    static final int DEVICE_MANUFACTURER = 7;
    static final int DEVICE_MODEL = 8;
    static final int DEVICE_SERIAL_NUMBER = 9;
    static final int DEVICE_FRIENDLY_NAME = 12;
    /** WPD_RESOURCE_DEFAULT: the content of an object. */
    static final int RESOURCE_DEFAULT = 0;

    // content types and formats
    static final String CONTENT_TYPE_FOLDER = "27e2e392-a111-48e0-ab0c-e17705a05f85";
    static final String CONTENT_TYPE_FUNCTIONAL_OBJECT = "99ed0160-17ff-4c44-9d98-1d7a6f941921";
    static final String CONTENT_TYPE_GENERIC_FILE = "0085e0a6-8d34-45d7-bc5c-447e59c73d48";
    static final String FORMAT_UNSPECIFIED = "30000000-ae6c-4804-98ba-c57b46965fe7";

    // PROPVARIANT types
    static final short VT_DATE = 7;
    static final short VT_LPWSTR = 31;
    static final short VT_FILETIME = 64;
    /** The size of a PROPVARIANT on 64 bits. */
    static final long PROP_VARIANT_SIZE = 24;
}
