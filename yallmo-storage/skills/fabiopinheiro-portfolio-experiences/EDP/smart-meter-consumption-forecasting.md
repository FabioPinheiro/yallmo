# EDP / PREDIS — smart-meter electricity-consumption forecasting

## Identity

- **Company:** EDP / EDP Inovação
- **Project / product:** PREDIS
- **Domain:** Energy data, smart meters, forecasting and machine learning
- **Role / title:** DevOps / trainee
- **Employment type:** Employment / trainee placement
- **Dates:** Sep 2015 – May 2016
- **Location / working model:** Lisbon, Portugal
- **Links:** Internal project material — not public

## Project context

PREDIS ultimately aimed to predict electricity consumption for the following five minutes using live smart-meter data. The central engineering challenge was ingesting that high-volume live data and making it available in a Hadoop-based data lake in a form suitable for downstream processing. The source Oracle database held terabytes of data.

## My remit and ownership

- Worked on the platform, data-integration and Spark components that made live smart-meter data available for downstream electricity-consumption forecasting.
- Ingested live smart-meter data into Oracle, then captured it using GoldenGate for the Hadoop-based data lake and downstream processing.
- Helped make data-science and forecasting requirements executable on the cluster.
- Worked with the Hadoop/Spark platform and its security configuration, including Kerberos and Active Directory.

## Data flow

```text
Smart meters → Oracle database → GoldenGate capture → Hadoop-based data lake → forecasting / ML processing
```

- **Source and storage:** Live smart-meter data was first recorded in Oracle, which contained terabytes of data.
- **Integration:** GoldenGate captured the Oracle data and made it available in the Hadoop-based data lake for downstream processing.
- **Primary engineering objective:** Ingest and expose the live data in a processable form despite its volume and replication constraints.
- **Final business objective:** Use the available data in algorithms that forecast electricity consumption five minutes ahead.
- **Platform context:** Hadoop and Spark were used for big-data and cluster-based processing.

## Reliability and performance considerations

- The data volume meant that replication could not keep up with processing data into the clone.
- As a result, the replication guarantee was switched off. **TODO:** confirm the exact GoldenGate/Oracle setting, what “replication guarantee” meant operationally, and its data-loss/consistency implications before using this statement externally.
- This is evidence of working with the trade-offs between ingestion throughput, replication lag, clone capacity and forecasting-data availability.

## Technologies and practices

- **Data sources and integration:** Smart meters, Oracle, GoldenGate
- **Data platform:** Hadoop, Spark, cluster computing
- **Data processing:** Streaming/live data ingestion, ETL/ELT, forecasting and machine-learning pipelines
- **Security:** Kerberos, Active Directory
- **Domain knowledge:** Electricity consumption, short-horizon forecasting and energy data

## CV-ready bullets

- Worked on the PREDIS data platform, ingesting live smart-meter data through Oracle and GoldenGate into a Hadoop-based data lake for downstream processing and five-minute-ahead electricity-consumption forecasting.
- Helped make data-science and forecasting requirements executable over the data in a multi-terabyte Oracle DB.
- Worked with the throughput and replication trade-offs of ingesting high-volume live meter data into a clone for downstream processing. **Confirm the precise replication behaviour before external use.**

## Cover-letter angle

This project demonstrates practical experience of real-time energy-data ingestion and availability: using Oracle/GoldenGate to make live smart-meter data processable in a Hadoop-based data lake for short-horizon electricity-demand forecasting. It is relevant to streaming, data engineering, Spark, ETL/ELT and large-volume data roles.

## Keywords for tailoring

Smart meters, energy data, electricity consumption, forecasting, Oracle, GoldenGate, Hadoop, Spark, streaming data, ETL, ELT, machine learning, distributed processing, data replication, high-volume data

## Open questions / gaps

- Which forecasting or machine-learning algorithms were implemented or adapted? Do not claim individual models until confirmed.
- How did GoldenGate deliver data to the downstream forecasting process: files, queues, tables or another mechanism?
- What was the data rate, number of smart meters, cluster scale and forecasting accuracy/latency?
- What exactly was the replication guarantee that was disabled, why could the clone not keep up, and what consistency or loss trade-off did this create?
- What was Fábio’s direct implementation ownership versus platform support, data integration and algorithm adaptation?
